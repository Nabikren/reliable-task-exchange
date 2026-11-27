-- C03: доставка outbox во внешний сервис — lease, попытки доставки (attempt_id), повторы и ручной retry.
-- V1 и V2 не изменяются. Все отметки времени — timestamptz (UTC).

-- Честные состояния первой доставки. DELIVERY_ACCEPTED — внешний сервис подтвердил приём, но это не
-- подтверждённое бизнес-исполнение.
alter table task drop constraint task_status_check;
alter table task add constraint task_status_check
    check (status in ('PENDING_DELIVERY', 'DELIVERY_ACCEPTED', 'DELIVERY_PROBLEM'));

-- Outbox: состояния, lease и учёт попыток.
alter table task_outbox drop constraint task_outbox_status_check;
alter table task_outbox
    add column lease_token          uuid,
    add column locked_by            varchar(128),
    add column locked_until         timestamptz,
    add column attempt_count        integer      not null default 0,
    add column manual_retry_pending boolean      not null default false,
    add column last_error_code      varchar(64),
    add column last_error_detail    varchar(300),
    add column acknowledged_at      timestamptz,
    add column updated_at           timestamptz;

update task_outbox set updated_at = created_at where updated_at is null;
alter table task_outbox alter column updated_at set not null;

-- Вставки в форме V2 (без updated_at) остаются корректными: значение по умолчанию — created_at.
create function task_outbox_default_updated_at() returns trigger
    language plpgsql as
$$
begin
    new.updated_at := coalesce(new.updated_at, new.created_at);
    return new;
end;
$$;

create trigger task_outbox_default_updated_at
    before insert on task_outbox
    for each row execute function task_outbox_default_updated_at();

alter table task_outbox
    add constraint task_outbox_status_check
        check (status in ('PENDING', 'IN_PROGRESS', 'ACKNOWLEDGED', 'PARKED')),
    add constraint task_outbox_lease_token_uk unique (lease_token),
    -- Lease существует ровно в состоянии IN_PROGRESS и всегда полная: токен, владелец и срок.
    add constraint task_outbox_lease_check check (
        (status = 'IN_PROGRESS') = (lease_token is not null)
        and (lease_token is null) = (locked_by is null)
        and (lease_token is null) = (locked_until is null)),
    add constraint task_outbox_attempt_count_check check (attempt_count >= 0),
    add constraint task_outbox_acknowledged_check check ((status = 'ACKNOWLEDGED') = (acknowledged_at is not null)),
    add constraint task_outbox_updated_check check (updated_at >= created_at);

comment on column task_outbox.lease_token is 'Уникальный токен конкретного захвата worker; завершение — CAS по outbox_id + lease_token';
comment on column task_outbox.locked_until is 'Срок lease; после него запись восстанавливается, незавершённая попытка становится ABANDONED_UNKNOWN';
comment on column task_outbox.attempt_count is 'Число фактически начатых попыток; номер следующей = attempt_count + 1';
comment on column task_outbox.manual_retry_pending is 'Следующая попытка запущена ручным повтором оператора (trigger MANUAL)';

-- Восстановление истёкших lease.
create index task_outbox_expired_lease_idx on task_outbox (locked_until, outbox_id) where status = 'IN_PROGRESS';

-- Попытки доставки: одна строка на каждую фактическую HTTP-отправку.
create table task_delivery_attempt (
    attempt_id     uuid         primary key,
    outbox_id      bigint       not null,
    task_id        uuid         not null,
    business_key   uuid         not null,
    attempt_number integer      not null,
    trigger_type   varchar(16)  not null,
    outcome        varchar(32)  not null,
    lease_token    uuid         not null,
    worker_id      varchar(128) not null,
    started_at     timestamptz  not null,
    finished_at    timestamptz,
    http_status    integer,
    error_code     varchar(64),
    error_detail   varchar(300),
    constraint task_delivery_attempt_outbox_fk foreign key (outbox_id) references task_outbox (outbox_id),
    constraint task_delivery_attempt_task_fk foreign key (task_id, business_key) references task (task_id, business_key),
    constraint task_delivery_attempt_number_uk unique (task_id, attempt_number),
    constraint task_delivery_attempt_lease_uk unique (lease_token),
    constraint task_delivery_attempt_number_check check (attempt_number >= 1),
    constraint task_delivery_attempt_trigger_check check (trigger_type in ('AUTOMATIC', 'MANUAL')),
    constraint task_delivery_attempt_outcome_check check (outcome in (
        'IN_PROGRESS', 'ACKNOWLEDGED', 'RETRYABLE_ERROR', 'UNKNOWN', 'PERMANENT_ERROR', 'PROTOCOL_ERROR',
        'ABANDONED_UNKNOWN')),
    constraint task_delivery_attempt_finished_check check ((outcome = 'IN_PROGRESS') = (finished_at is null)),
    constraint task_delivery_attempt_time_check check (finished_at is null or finished_at >= started_at),
    constraint task_delivery_attempt_http_status_check check (http_status is null or http_status between 100 and 599)
);

comment on table task_delivery_attempt is 'Фактические попытки доставки: новый attempt_id на каждую HTTP-отправку, business_key стабилен';

create index task_delivery_attempt_task_idx on task_delivery_attempt (task_id, attempt_number);
-- Не более одной незавершённой попытки на outbox.
create unique index task_delivery_attempt_open_uk on task_delivery_attempt (outbox_id) where outcome = 'IN_PROGRESS';

-- Попытка неизменна по идентичности: разрешено только однократное завершение IN_PROGRESS -> итог.
create function task_delivery_attempt_guard() returns trigger
    language plpgsql as
$$
begin
    if tg_op <> 'UPDATE' then
        raise exception 'task_delivery_attempt rows cannot be removed: % is not allowed', tg_op using errcode = 'P0001';
    end if;
    if old.outcome <> 'IN_PROGRESS' then
        raise exception 'task_delivery_attempt % is already finished', old.attempt_id using errcode = 'P0001';
    end if;
    if new.attempt_id <> old.attempt_id or new.outbox_id <> old.outbox_id or new.task_id <> old.task_id
            or new.business_key <> old.business_key or new.attempt_number <> old.attempt_number
            or new.trigger_type <> old.trigger_type or new.lease_token <> old.lease_token
            or new.worker_id <> old.worker_id or new.started_at <> old.started_at then
        raise exception 'task_delivery_attempt identity is immutable' using errcode = 'P0001';
    end if;
    return new;
end;
$$;

create trigger task_delivery_attempt_guard_update_delete
    before update or delete on task_delivery_attempt
    for each row execute function task_delivery_attempt_guard();

create trigger task_delivery_attempt_guard_truncate
    before truncate on task_delivery_attempt
    for each statement execute function task_audit_event_reject_change();

-- Идемпотентность операционных действий оператора. Отдельная от создания заданий область ключей.
create table task_operator_action (
    operator_id         bigint       not null,
    idempotency_key     varchar(128) not null,
    action_type         varchar(32)  not null,
    task_id             uuid         not null,
    fingerprint_version smallint     not null,
    request_fingerprint char(64)     not null,
    reason              varchar(500) not null,
    previous_status     varchar(16)  not null,
    scheduled_at        timestamptz  not null,
    created_at          timestamptz  not null,
    constraint task_operator_action_pk primary key (operator_id, idempotency_key),
    constraint task_operator_action_operator_fk foreign key (operator_id) references demo_user (id),
    constraint task_operator_action_task_fk foreign key (task_id) references task (task_id),
    constraint task_operator_action_type_check check (action_type in ('MANUAL_RETRY')),
    constraint task_operator_action_key_check check (idempotency_key <> '' and idempotency_key = btrim(idempotency_key)),
    constraint task_operator_action_fingerprint_check check (request_fingerprint ~ '^[0-9a-f]{64}$'),
    constraint task_operator_action_fingerprint_version_check check (fingerprint_version >= 1),
    constraint task_operator_action_reason_check check (reason <> '' and reason = btrim(reason)),
    constraint task_operator_action_previous_status_check check (previous_status in ('PENDING', 'PARKED'))
);

comment on table task_operator_action is 'Ключи повтора операционных действий оператора: (оператор, Idempotency-Key) -> результат';

create index task_operator_action_task_idx on task_operator_action (task_id, created_at);

-- Новые события append-only аудита.
alter table task_audit_event drop constraint task_audit_event_type_check;
alter table task_audit_event add constraint task_audit_event_type_check check (event_type in (
    'TASK_CREATED', 'DELIVERY_ATTEMPT_STARTED', 'DELIVERY_ACKNOWLEDGED', 'DELIVERY_RETRY_SCHEDULED',
    'DELIVERY_PARKED', 'DELIVERY_LEASE_RECOVERED', 'MANUAL_RETRY_REQUESTED'));
