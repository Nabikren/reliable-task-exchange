-- C04: внешняя бизнес-операция, принятые попытки, однократное исполнение, fault plan и result outbox.
-- V1 не изменяется. Все отметки времени — timestamptz (UTC). Таблицы живут только в БД эмулятора.

-- Общая защита append-only таблиц.
create function ext_reject_change() returns trigger
    language plpgsql as
$$
begin
    raise exception '% is append-only: % is not allowed', tg_table_name, tg_op using errcode = 'P0001';
end;
$$;

-- Сохраняемый конечный fault plan. Одна строка (id = 1). Режим применяется к следующим N подходящим
-- запросам/операциям и автоматически возвращается к NORMAL; расход — атомарный UPDATE под блокировкой строки.
create table ext_fault_plan (
    id                 smallint    primary key,
    delivery_mode      varchar(40) not null,
    delivery_remaining integer     not null,
    result_mode        varchar(20) not null,
    result_remaining   integer     not null,
    result_delay_ms    bigint      not null,
    version            bigint      not null,
    updated_at         timestamptz not null,
    constraint ext_fault_plan_singleton_check check (id = 1),
    constraint ext_fault_plan_delivery_mode_check check (delivery_mode in
        ('NORMAL', 'UNAVAILABLE', 'TEMPORARY_ERROR', 'CONTENT_REJECTED', 'LOSE_RESPONSE_AFTER_EXECUTION')),
    constraint ext_fault_plan_delivery_remaining_check check (
        (delivery_mode = 'NORMAL' and delivery_remaining = 0)
        or (delivery_mode <> 'NORMAL' and delivery_remaining between 1 and 1000)),
    constraint ext_fault_plan_result_mode_check check (result_mode in
        ('NORMAL', 'DELAYED', 'DUPLICATE', 'OLD_AFTER_NEW', 'MALFORMED')),
    constraint ext_fault_plan_result_remaining_check check (
        (result_mode = 'NORMAL' and result_remaining = 0)
        or (result_mode <> 'NORMAL' and result_remaining between 1 and 1000)),
    constraint ext_fault_plan_result_delay_check check (result_delay_ms between 0 and 3600000),
    constraint ext_fault_plan_version_check check (version >= 1)
);

comment on table ext_fault_plan is 'Конечный детерминированный сценарий сбоев (локальный демо-стенд)';

insert into ext_fault_plan (id, delivery_mode, delivery_remaining, result_mode, result_remaining, result_delay_ms,
                            version, updated_at)
values (1, 'NORMAL', 0, 'NORMAL', 0, 0, 1, now());

-- Внешняя бизнес-операция: одна на businessKey.
create table ext_operation (
    business_key        uuid          primary key,
    task_id             uuid          not null,
    schema_version      smallint      not null,
    title               varchar(200)  not null,
    description         varchar(4000) not null,
    payload_fingerprint char(64)      not null,
    state               varchar(16)   not null,
    result_mode         varchar(20)   not null,
    result_delay_ms     bigint        not null,
    accepted_at         timestamptz   not null,
    executed_at         timestamptz,
    updated_at          timestamptz   not null,
    constraint ext_operation_state_check check (state in ('ACCEPTED', 'EXECUTED')),
    constraint ext_operation_executed_check check ((state = 'EXECUTED') = (executed_at is not null)),
    constraint ext_operation_time_check check (executed_at is null or executed_at >= accepted_at),
    constraint ext_operation_result_mode_check check (result_mode in
        ('NORMAL', 'DELAYED', 'DUPLICATE', 'OLD_AFTER_NEW', 'MALFORMED')),
    constraint ext_operation_result_delay_check check (result_delay_ms between 0 and 3600000),
    constraint ext_operation_fingerprint_check check (payload_fingerprint ~ '^[0-9a-f]{64}$'),
    constraint ext_operation_title_check check (title <> ''),
    constraint ext_operation_description_check check (description <> '')
);

comment on table ext_operation is 'Внешняя бизнес-операция: принятие (ACCEPTED) отделено от фактического исполнения (EXECUTED)';
comment on column ext_operation.result_mode is 'Result plan, зафиксированный в момент принятия';

create index ext_operation_pending_idx on ext_operation (accepted_at, business_key) where state = 'ACCEPTED';
create index ext_operation_task_idx on ext_operation (task_id);
create index ext_operation_list_idx on ext_operation (accepted_at desc, business_key desc);

-- Принятые попытки доставки (одна строка на attemptId; порядок приёма — accept_seq).
create table ext_delivery_attempt (
    attempt_id          uuid        primary key,
    accept_seq          bigint      generated always as identity,
    business_key        uuid        not null,
    task_id             uuid        not null,
    payload_fingerprint char(64)    not null,
    response_disposition varchar(20) not null,
    received_at         timestamptz not null,
    constraint ext_delivery_attempt_seq_uk unique (accept_seq),
    constraint ext_delivery_attempt_operation_fk foreign key (business_key) references ext_operation (business_key),
    constraint ext_delivery_attempt_disposition_check check (response_disposition in ('ACK_SENT', 'RESPONSE_LOST')),
    constraint ext_delivery_attempt_fingerprint_check check (payload_fingerprint ~ '^[0-9a-f]{64}$')
);

comment on table ext_delivery_attempt is 'Все принятые attemptId: новый attemptId известного businessKey — новая строка, но не новое исполнение';

create index ext_delivery_attempt_operation_idx on ext_delivery_attempt (business_key, accept_seq);

create trigger ext_delivery_attempt_append_only before update or delete on ext_delivery_attempt
    for each row execute function ext_reject_change();
create trigger ext_delivery_attempt_no_truncate before truncate on ext_delivery_attempt
    for each statement execute function ext_reject_change();

-- Факт исполнения: не более одной строки на businessKey (источник истины executionCount).
create table ext_execution (
    execution_id bigint      generated always as identity primary key,
    business_key uuid        not null,
    executed_at  timestamptz not null,
    executed_by  varchar(128) not null,
    constraint ext_execution_once_uk unique (business_key),
    constraint ext_execution_operation_fk foreign key (business_key) references ext_operation (business_key)
);

comment on table ext_execution is 'Фактические исполнения. unique(business_key) гарантирует не более одного исполнения';

create trigger ext_execution_append_only before update or delete on ext_execution
    for each row execute function ext_reject_change();
create trigger ext_execution_no_truncate before truncate on ext_execution
    for each statement execute function ext_reject_change();

-- Диагностика каждого распознанного входа, в том числе отказов до принятия.
create table ext_ingress_event (
    event_id     bigint       generated always as identity primary key,
    received_at  timestamptz  not null,
    outcome      varchar(32)  not null,
    http_status  integer      not null,
    fault_mode   varchar(40),
    attempt_id   uuid,
    business_key uuid,
    task_id      uuid,
    detail       varchar(300),
    constraint ext_ingress_event_outcome_check check (outcome in (
        'ACCEPTED_NEW_OPERATION', 'ACCEPTED_NEW_ATTEMPT', 'REPLAYED_ATTEMPT', 'FAULT_UNAVAILABLE',
        'FAULT_TEMPORARY_ERROR', 'FAULT_CONTENT_REJECTED', 'CONFLICT', 'INVALID')),
    constraint ext_ingress_event_status_check check (http_status between 100 and 599)
);

comment on table ext_ingress_event is 'Журнал входящих запросов POST /api/external/tasks и их исходов';

create index ext_ingress_event_business_idx on ext_ingress_event (business_key, event_id);

create trigger ext_ingress_event_append_only before update or delete on ext_ingress_event
    for each row execute function ext_reject_change();
create trigger ext_ingress_event_no_truncate before truncate on ext_ingress_event
    for each statement execute function ext_reject_change();

-- Логические сообщения результата (message identity не связана с attemptId доставки задания).
create table ext_result_message (
    message_id          uuid         primary key,
    business_key        uuid         not null,
    message_seq         smallint     not null,
    result_status       varchar(16)  not null,
    external_created_at timestamptz  not null,
    details             varchar(300) not null,
    malformed           boolean      not null,
    created_at          timestamptz  not null,
    constraint ext_result_message_operation_fk foreign key (business_key) references ext_operation (business_key),
    constraint ext_result_message_seq_uk unique (business_key, message_seq),
    constraint ext_result_message_status_check check (result_status in ('STARTED', 'COMPLETED'))
);

create trigger ext_result_message_append_only before update or delete on ext_result_message
    for each row execute function ext_reject_change();
create trigger ext_result_message_no_truncate before truncate on ext_result_message
    for each statement execute function ext_reject_change();

-- Result outbox: одна строка на каждую запланированную отправку (DUPLICATE — две отправки одного messageId).
create table ext_result_dispatch (
    dispatch_id    bigint       generated always as identity primary key,
    message_id     uuid         not null,
    business_key   uuid         not null,
    dispatch_seq   smallint     not null,
    state          varchar(16)  not null,
    due_at         timestamptz  not null,
    attempt_count  integer      not null default 0,
    lease_token    uuid,
    locked_by      varchar(128),
    locked_until   timestamptz,
    last_error_code varchar(64),
    delivered_at   timestamptz,
    created_at     timestamptz  not null,
    updated_at     timestamptz  not null,
    constraint ext_result_dispatch_message_fk foreign key (message_id) references ext_result_message (message_id),
    constraint ext_result_dispatch_operation_fk foreign key (business_key) references ext_operation (business_key),
    constraint ext_result_dispatch_seq_uk unique (business_key, dispatch_seq),
    constraint ext_result_dispatch_lease_uk unique (lease_token),
    constraint ext_result_dispatch_state_check check (state in ('PENDING', 'IN_PROGRESS', 'DELIVERED')),
    constraint ext_result_dispatch_lease_check check (
        (state = 'IN_PROGRESS') = (lease_token is not null)
        and (lease_token is null) = (locked_by is null)
        and (lease_token is null) = (locked_until is null)),
    constraint ext_result_dispatch_delivered_check check ((state = 'DELIVERED') = (delivered_at is not null)),
    constraint ext_result_dispatch_attempts_check check (attempt_count >= 0)
);

comment on table ext_result_dispatch is 'Result outbox: порядок отправки внутри операции — dispatch_seq';

create index ext_result_dispatch_due_idx on ext_result_dispatch (due_at, dispatch_id) where state = 'PENDING';
create index ext_result_dispatch_expired_idx on ext_result_dispatch (locked_until) where state = 'IN_PROGRESS';

-- История HTTP-отправок результата.
create table ext_result_send_attempt (
    send_attempt_id bigint      generated always as identity primary key,
    dispatch_id     bigint      not null,
    attempt_number  integer     not null,
    lease_token     uuid        not null,
    outcome         varchar(20) not null,
    started_at      timestamptz not null,
    finished_at     timestamptz,
    http_status     integer,
    error_code      varchar(64),
    constraint ext_result_send_attempt_dispatch_fk foreign key (dispatch_id) references ext_result_dispatch (dispatch_id),
    constraint ext_result_send_attempt_number_uk unique (dispatch_id, attempt_number),
    constraint ext_result_send_attempt_lease_uk unique (lease_token),
    constraint ext_result_send_attempt_outcome_check check (outcome in
        ('IN_PROGRESS', 'DELIVERED', 'FAILED', 'ABANDONED')),
    constraint ext_result_send_attempt_finished_check check ((outcome = 'IN_PROGRESS') = (finished_at is null)),
    constraint ext_result_send_attempt_status_check check (http_status is null or http_status between 100 and 599)
);

create function ext_result_send_attempt_guard() returns trigger
    language plpgsql as
$$
begin
    if tg_op <> 'UPDATE' or old.outcome <> 'IN_PROGRESS' or new.dispatch_id <> old.dispatch_id
            or new.attempt_number <> old.attempt_number or new.lease_token <> old.lease_token
            or new.started_at <> old.started_at then
        raise exception 'ext_result_send_attempt allows only a single completion of an open attempt'
            using errcode = 'P0001';
    end if;
    return new;
end;
$$;

create trigger ext_result_send_attempt_guard before update or delete on ext_result_send_attempt
    for each row execute function ext_result_send_attempt_guard();
create trigger ext_result_send_attempt_no_truncate before truncate on ext_result_send_attempt
    for each statement execute function ext_reject_change();
