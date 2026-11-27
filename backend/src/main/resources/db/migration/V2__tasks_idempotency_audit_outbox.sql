-- C02: бизнес-задания, идемпотентное создание, append-only аудит и outbox будущей доставки.
-- V1 не изменяется. Все отметки времени — timestamptz (UTC).

-- Задание инициатора. task_id — внутренний идентификатор, business_key — отдельный стабильный
-- идентификатор единственного будущего внешнего исполнения. Оба — случайные UUID, не hash содержимого.
create table task (
    task_id      uuid          primary key,
    business_key uuid          not null,
    initiator_id bigint        not null,
    title        varchar(200)  not null,
    description  varchar(4000) not null,
    status       varchar(32)   not null,
    created_at   timestamptz   not null,
    updated_at   timestamptz   not null,
    constraint task_business_key_uk unique (business_key),
    constraint task_id_business_key_uk unique (task_id, business_key),
    constraint task_id_initiator_uk unique (task_id, initiator_id),
    constraint task_ids_distinct_check check (task_id <> business_key),
    constraint task_initiator_fk foreign key (initiator_id) references demo_user (id),
    constraint task_title_check check (title <> '' and title = btrim(title)),
    constraint task_description_check check (description <> '' and description = btrim(description)),
    constraint task_status_check check (status in ('PENDING_DELIVERY')),
    constraint task_updated_after_created_check check (updated_at >= created_at)
);

comment on table task is 'Бизнес-задание инициатора (C02)';
comment on column task.task_id is 'Внутренний идентификатор задания (случайный UUID)';
comment on column task.business_key is 'Ключ единственного внешнего исполнения (случайный UUID, стабилен при повторах доставки)';
comment on column task.initiator_id is 'Владелец: аутентифицированный инициатор, никогда не из тела запроса';
comment on column task.status is 'Машинный код состояния. PENDING_DELIVERY — принято системой, доставка ещё не выполнялась';

-- Собственный список инициатора и общий список оператора: детерминированная сортировка
-- created_at desc, task_id desc.
create index task_initiator_created_idx on task (initiator_id, created_at desc, task_id desc);
create index task_created_idx on task (created_at desc, task_id desc);

-- Запись идемпотентности HTTP-submit. Область ключа — конкретный инициатор.
-- Внешний ключ на task отложен до commit: ключ «захватывается» первым insert ... on conflict do nothing,
-- после чего в той же транзакции создаются task, audit и outbox.
create table task_idempotency (
    initiator_id        bigint      not null,
    idempotency_key     varchar(128) not null,
    fingerprint_version smallint    not null,
    request_fingerprint char(64)    not null,
    task_id             uuid        not null,
    created_at          timestamptz not null,
    constraint task_idempotency_pk primary key (initiator_id, idempotency_key),
    constraint task_idempotency_task_uk unique (task_id),
    constraint task_idempotency_initiator_fk foreign key (initiator_id) references demo_user (id),
    constraint task_idempotency_task_fk foreign key (task_id, initiator_id)
        references task (task_id, initiator_id) deferrable initially deferred,
    constraint task_idempotency_key_check check (idempotency_key <> '' and idempotency_key = btrim(idempotency_key)),
    constraint task_idempotency_fingerprint_version_check check (fingerprint_version >= 1),
    constraint task_idempotency_fingerprint_check check (request_fingerprint ~ '^[0-9a-f]{64}$')
);

comment on table task_idempotency is 'Ключи повтора HTTP-submit: (инициатор, Idempotency-Key) -> задание';
comment on column task_idempotency.request_fingerprint is 'SHA-256 (hex) версионированной канонизации нормализованных полей запроса';

-- Append-only аудит. Порядок событий задаётся event_id (identity).
create table task_audit_event (
    event_id      bigint      generated always as identity primary key,
    task_id       uuid        not null,
    event_type    varchar(64) not null,
    actor_user_id bigint,
    actor_role    varchar(32) not null,
    occurred_at   timestamptz not null,
    details       jsonb       not null default '{}'::jsonb,
    constraint task_audit_event_task_fk foreign key (task_id) references task (task_id),
    constraint task_audit_event_actor_fk foreign key (actor_user_id) references demo_user (id),
    constraint task_audit_event_type_check check (event_type in ('TASK_CREATED')),
    constraint task_audit_event_actor_role_check check (actor_role in ('INITIATOR', 'OPERATOR', 'SYSTEM')),
    constraint task_audit_event_actor_check check ((actor_role = 'SYSTEM') = (actor_user_id is null)),
    constraint task_audit_event_details_check check (jsonb_typeof(details) = 'object')
);

comment on table task_audit_event is 'Append-only аудит значимых событий задания; UPDATE/DELETE/TRUNCATE запрещены триггерами';

create index task_audit_event_task_idx on task_audit_event (task_id, event_id);
create unique index task_audit_event_created_once_uk on task_audit_event (task_id) where event_type = 'TASK_CREATED';

create function task_audit_event_reject_change() returns trigger
    language plpgsql as
$$
begin
    raise exception 'task_audit_event is append-only: % is not allowed', tg_op
        using errcode = 'P0001', hint = 'Audit events can only be inserted';
end;
$$;

create trigger task_audit_event_no_update_delete
    before update or delete on task_audit_event
    for each row execute function task_audit_event_reject_change();

create trigger task_audit_event_no_truncate
    before truncate on task_audit_event
    for each statement execute function task_audit_event_reject_change();

-- Outbox будущей доставки. Worker и попытки доставки (attempt_id) появятся на этапе доставки.
create table task_outbox (
    outbox_id      bigint      generated always as identity primary key,
    task_id        uuid        not null,
    business_key   uuid        not null,
    message_type   varchar(64) not null,
    schema_version smallint    not null,
    payload        jsonb       not null,
    status         varchar(16) not null,
    available_at   timestamptz not null,
    created_at     timestamptz not null,
    constraint task_outbox_task_uk unique (task_id),
    constraint task_outbox_task_fk foreign key (task_id, business_key) references task (task_id, business_key),
    constraint task_outbox_message_type_check check (message_type in ('TASK_DELIVERY')),
    constraint task_outbox_schema_version_check check (schema_version >= 1),
    constraint task_outbox_payload_check check (jsonb_typeof(payload) = 'object'),
    constraint task_outbox_status_check check (status in ('PENDING'))
);

comment on table task_outbox is 'Транзакционный outbox будущей доставки задания во внешнюю систему';

-- Будущий выбор готовых к доставке записей: status = PENDING and available_at <= now() order by available_at.
create index task_outbox_pending_idx on task_outbox (available_at, outbox_id) where status = 'PENDING';
