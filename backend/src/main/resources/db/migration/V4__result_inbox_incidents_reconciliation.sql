-- C05: inbox входящих результатов, подтверждённый факт исполнения, операционные инциденты и reconciliation.
-- V1–V3 не изменяются. Все отметки времени — timestamptz (UTC).
--
-- Три независимых понятия хранятся раздельно:
--   доставка задания     — task.status / task_outbox / task_delivery_attempt (C03);
--   фактическое исполнение — task_result_state.confirmed_* (только валидный входящий COMPLETED);
--   операционный инцидент — task_incident (может быть закрыт оператором без результата).

create function rte_reject_change() returns trigger
    language plpgsql as
$$
begin
    raise exception '% is append-only: % is not allowed', tg_table_name, tg_op
        using errcode = 'P0001', hint = 'Rows can only be inserted';
end;
$$;

-- Порядок фактического получения backend. Номер берётся первым действием транзакции приёма, поэтому
-- более ранний HTTP-запрос имеет меньший номер независимо от порядка commit.
create sequence task_result_arrival_seq as bigint;

-- Каждый HTTP-вызов callback — одна неизменяемая строка, включая неразбираемые, слишком большие, неизвестные
-- businessKey, повторы и конфликты.
create table task_result_receipt (
    arrival_seq         bigint       primary key,
    received_at         timestamptz  not null,
    content_type        varchar(100),
    declared_length     bigint,
    observed_bytes      integer      not null,
    body_truncated      boolean      not null,
    body_sha256         char(64)     not null,
    raw_payload         bytea        not null,
    outcome             varchar(40)  not null,
    http_status         integer      not null,
    error_field         varchar(64),
    schema_version      integer,
    message_id          uuid,
    business_key        uuid,
    task_id             uuid,
    result_status       varchar(16),
    external_created_at timestamptz,
    details             varchar(300),
    constraint task_result_receipt_task_fk foreign key (task_id) references task (task_id),
    constraint task_result_receipt_outcome_check check (outcome in (
        'ACCEPTED', 'DUPLICATE', 'MESSAGE_ID_CONFLICT', 'MALFORMED_JSON', 'PAYLOAD_TOO_LARGE', 'INVALID_FIELD',
        'SCHEMA_VERSION_UNSUPPORTED', 'UNKNOWN_BUSINESS_KEY')),
    constraint task_result_receipt_status_check check (http_status between 200 and 599),
    constraint task_result_receipt_sha_check check (body_sha256 ~ '^[0-9a-f]{64}$'),
    constraint task_result_receipt_bytes_check check (observed_bytes >= 0 and octet_length(raw_payload) <= 16384),
    constraint task_result_receipt_declared_check check (declared_length is null or declared_length >= 0),
    -- Извлечённые поля сохраняются только целиком и только после успешной валидации v1.
    constraint task_result_receipt_fields_check check (
        (message_id is null) = (business_key is null)
        and (message_id is null) = (result_status is null)
        and (message_id is null) = (external_created_at is null)
        and (message_id is null) = (details is null)
        and (message_id is null) = (schema_version is null)),
    constraint task_result_receipt_result_status_check check (result_status is null
        or result_status in ('STARTED', 'COMPLETED')),
    constraint task_result_receipt_validated_check check (
        (outcome in ('ACCEPTED', 'DUPLICATE', 'MESSAGE_ID_CONFLICT', 'UNKNOWN_BUSINESS_KEY')) = (message_id is not null)),
    constraint task_result_receipt_task_check check (
        (outcome in ('ACCEPTED', 'DUPLICATE')) <= (task_id is not null)
        and (outcome <> 'UNKNOWN_BUSINESS_KEY' or task_id is null))
);

comment on table task_result_receipt is 'Append-only журнал HTTP-вызовов POST /api/external/results; arrival_seq — порядок получения backend';
comment on column task_result_receipt.raw_payload is 'Тело целиком (до 16 KiB); для PAYLOAD_TOO_LARGE — только первые 1024 байта';
comment on column task_result_receipt.body_sha256 is 'SHA-256 прочитанных байтов: всего тела либо (body_truncated) прочитанного префикса';
comment on column task_result_receipt.declared_length is 'Content-Length запроса, если был объявлен (исходная длина oversized-тела)';

create index task_result_receipt_task_idx on task_result_receipt (task_id, arrival_seq);
create index task_result_receipt_message_idx on task_result_receipt (message_id, arrival_seq);

create trigger task_result_receipt_no_update_delete before update or delete on task_result_receipt
    for each row execute function rte_reject_change();
create trigger task_result_receipt_no_truncate before truncate on task_result_receipt
    for each statement execute function rte_reject_change();

-- Логическое сообщение результата: одно на messageId, канонический отпечаток валидированных полей.
create table task_result_message (
    message_id          uuid         primary key,
    task_id             uuid         not null,
    business_key        uuid         not null,
    fingerprint         char(64)     not null,
    result_status       varchar(16)  not null,
    external_created_at timestamptz  not null,
    details             varchar(300) not null,
    first_arrival_seq   bigint       not null,
    accepted_at         timestamptz  not null,
    constraint task_result_message_task_fk foreign key (task_id, business_key) references task (task_id, business_key),
    constraint task_result_message_receipt_fk foreign key (first_arrival_seq) references task_result_receipt (arrival_seq),
    constraint task_result_message_first_uk unique (first_arrival_seq),
    constraint task_result_message_fingerprint_check check (fingerprint ~ '^[0-9a-f]{64}$'),
    constraint task_result_message_status_check check (result_status in ('STARTED', 'COMPLETED')),
    constraint task_result_message_details_check check (details <> '' and details = btrim(details))
);

comment on table task_result_message is 'Логические сообщения результата: UNIQUE(message_id); повтор с тем же отпечатком — дубль, с другим — конфликт';

create index task_result_message_task_idx on task_result_message (task_id, first_arrival_seq);

create trigger task_result_message_no_update_delete before update or delete on task_result_message
    for each row execute function rte_reject_change();
create trigger task_result_message_no_truncate before truncate on task_result_message
    for each statement execute function rte_reject_change();

-- Проекция результата задания (отдельно от доставки). Строка появляется с первым принятым сообщением.
create table task_result_state (
    task_id               uuid         primary key,
    current_message_id    uuid         not null,
    current_arrival_seq   bigint       not null,
    current_result_status varchar(16)  not null,
    confirmed_message_id  uuid,
    confirmed_arrival_seq bigint,
    confirmed_at          timestamptz,
    first_accepted_at     timestamptz  not null,
    updated_at            timestamptz  not null,
    version               bigint       not null default 1,
    constraint task_result_state_task_fk foreign key (task_id) references task (task_id),
    constraint task_result_state_current_fk foreign key (current_message_id) references task_result_message (message_id),
    constraint task_result_state_confirmed_fk foreign key (confirmed_message_id) references task_result_message (message_id),
    constraint task_result_state_current_status_check check (current_result_status in ('STARTED', 'COMPLETED')),
    constraint task_result_state_confirmed_check check (
        (confirmed_message_id is null) = (confirmed_arrival_seq is null)
        and (confirmed_message_id is null) = (confirmed_at is null)),
    constraint task_result_state_version_check check (version >= 1)
);

comment on table task_result_state is 'Текущее принятое внешнее сообщение (по arrival_seq) и монотонный подтверждённый факт исполнения';
comment on column task_result_state.confirmed_at is 'Подтверждённое исполнение: первый валидный COMPLETED; однажды установленное не снимается';

-- Партиальный индекс отчёта выполненных.
create index task_result_state_confirmed_idx on task_result_state (confirmed_at desc, task_id desc)
    where confirmed_at is not null;

-- Инварианты проекции на уровне БД: текущее сообщение не откатывается к более раннему arrival_seq,
-- подтверждённый факт не снимается и не подменяется, версия растёт на 1 (CAS).
create function task_result_state_guard() returns trigger
    language plpgsql as
$$
begin
    if tg_op <> 'UPDATE' then
        raise exception 'task_result_state rows cannot be removed' using errcode = 'P0001';
    end if;
    if new.task_id <> old.task_id or new.first_accepted_at <> old.first_accepted_at then
        raise exception 'task_result_state identity is immutable' using errcode = 'P0001';
    end if;
    if new.current_arrival_seq < old.current_arrival_seq then
        raise exception 'current accepted message cannot move back in arrival order' using errcode = 'P0001';
    end if;
    if old.confirmed_message_id is not null and (new.confirmed_message_id is distinct from old.confirmed_message_id
            or new.confirmed_arrival_seq is distinct from old.confirmed_arrival_seq
            or new.confirmed_at is distinct from old.confirmed_at) then
        raise exception 'confirmed execution is monotonic and cannot be changed' using errcode = 'P0001';
    end if;
    if new.version <> old.version + 1 then
        raise exception 'task_result_state version must increase by one' using errcode = 'P0001';
    end if;
    return new;
end;
$$;

create trigger task_result_state_guard before update or delete on task_result_state
    for each row execute function task_result_state_guard();
create trigger task_result_state_no_truncate before truncate on task_result_state
    for each statement execute function rte_reject_change();

-- Операционный инцидент (очередь внимания оператора). Поколения: новая независимая проблема после закрытия
-- открывает новое поколение, а не скрывается старым решением.
create table task_incident (
    incident_id    bigint       generated always as identity primary key,
    task_id        uuid         not null,
    generation     integer      not null,
    state          varchar(32)  not null,
    open_reason    varchar(64)  not null,
    opened_at      timestamptz  not null,
    closed_at      timestamptz,
    closed_by      bigint,
    close_reason   varchar(500),
    close_code     varchar(64),
    constraint task_incident_task_fk foreign key (task_id) references task (task_id),
    constraint task_incident_closed_by_fk foreign key (closed_by) references demo_user (id),
    constraint task_incident_generation_uk unique (task_id, generation),
    constraint task_incident_generation_check check (generation >= 1),
    constraint task_incident_state_check check (state in ('OPEN', 'RESOLVED_WITHOUT_RESULT', 'AUTO_CLOSED')),
    constraint task_incident_open_reason_check check (open_reason in ('DELIVERY_PARKED')),
    constraint task_incident_closed_check check ((state = 'OPEN') = (closed_at is null)
        and (state = 'OPEN') = (close_code is null)),
    constraint task_incident_resolution_check check ((state = 'RESOLVED_WITHOUT_RESULT')
        = (closed_by is not null and close_reason is not null)),
    constraint task_incident_close_reason_check check (close_reason is null
        or (close_reason <> '' and close_reason = btrim(close_reason))),
    constraint task_incident_time_check check (closed_at is null or closed_at >= opened_at)
);

comment on table task_incident is 'Операционные инциденты задания; закрытие оператором не устанавливает факт исполнения';

create unique index task_incident_open_uk on task_incident (task_id) where state = 'OPEN';
create index task_incident_open_queue_idx on task_incident (opened_at, incident_id) where state = 'OPEN';

-- Закрытый инцидент неизменен; разрешено только однократное закрытие OPEN -> итог.
create function task_incident_guard() returns trigger
    language plpgsql as
$$
begin
    if tg_op <> 'UPDATE' then
        raise exception 'task_incident rows cannot be removed' using errcode = 'P0001';
    end if;
    if old.state <> 'OPEN' then
        raise exception 'task_incident % is already closed', old.incident_id using errcode = 'P0001';
    end if;
    if new.incident_id <> old.incident_id or new.task_id <> old.task_id or new.generation <> old.generation
            or new.open_reason <> old.open_reason or new.opened_at <> old.opened_at then
        raise exception 'task_incident identity is immutable' using errcode = 'P0001';
    end if;
    return new;
end;
$$;

create trigger task_incident_guard before update or delete on task_incident
    for each row execute function task_incident_guard();
create trigger task_incident_no_truncate before truncate on task_incident
    for each statement execute function rte_reject_change();

-- Существующие запаркованные доставки становятся открытыми инцидентами первого поколения.
insert into task_incident (task_id, generation, state, open_reason, opened_at)
select o.task_id, 1, 'OPEN', 'DELIVERY_PARKED', o.updated_at
from task_outbox o where o.status = 'PARKED';

-- Операторские действия: тот же реестр ключей (operator, Idempotency-Key) для ручного повтора и закрытия.
alter table task_operator_action drop constraint task_operator_action_type_check;
alter table task_operator_action drop constraint task_operator_action_previous_status_check;
alter table task_operator_action
    add column incident_id bigint,
    add constraint task_operator_action_incident_fk foreign key (incident_id) references task_incident (incident_id),
    add constraint task_operator_action_type_check check (action_type in ('MANUAL_RETRY', 'RESOLVE_WITHOUT_RESULT')),
    add constraint task_operator_action_previous_status_check check (previous_status in
        ('PENDING', 'IN_PROGRESS', 'ACKNOWLEDGED', 'PARKED')),
    add constraint task_operator_action_retry_status_check check (action_type <> 'MANUAL_RETRY'
        or previous_status in ('PENDING', 'PARKED')),
    add constraint task_operator_action_incident_check check ((action_type = 'RESOLVE_WITHOUT_RESULT')
        = (incident_id is not null));

comment on column task_operator_action.scheduled_at is 'MANUAL_RETRY — момент, с которого запись доступна worker; RESOLVE_WITHOUT_RESULT — момент закрытия инцидента';

-- Неизменяемые снимки сверки backend <-> внешний сервис (через HTTP diagnostics API).
create table task_reconciliation_run (
    run_id               uuid         primary key,
    task_id              uuid         not null,
    business_key         uuid         not null,
    operator_id          bigint       not null,
    started_at           timestamptz  not null,
    finished_at          timestamptz  not null,
    status               varchar(32)  not null,
    error_code           varchar(64),
    external_http_status integer,
    local_snapshot       jsonb        not null,
    external_snapshot    jsonb,
    discrepancies        jsonb        not null,
    constraint task_reconciliation_run_task_fk foreign key (task_id, business_key) references task (task_id, business_key),
    constraint task_reconciliation_run_operator_fk foreign key (operator_id) references demo_user (id),
    constraint task_reconciliation_run_status_check check (status in
        ('MATCHED', 'DISCREPANCIES_FOUND', 'EXTERNAL_UNAVAILABLE')),
    constraint task_reconciliation_run_error_check check ((status = 'EXTERNAL_UNAVAILABLE') = (error_code is not null)),
    constraint task_reconciliation_run_http_check check (external_http_status is null
        or external_http_status between 100 and 599),
    constraint task_reconciliation_run_time_check check (finished_at >= started_at),
    constraint task_reconciliation_run_local_check check (jsonb_typeof(local_snapshot) = 'object'),
    constraint task_reconciliation_run_external_check check (external_snapshot is null
        or jsonb_typeof(external_snapshot) = 'object'),
    constraint task_reconciliation_run_discrepancies_check check (jsonb_typeof(discrepancies) = 'array')
);

comment on table task_reconciliation_run is 'Append-only снимки сверки; сверка ничего не исправляет автоматически';

create index task_reconciliation_run_task_idx on task_reconciliation_run (task_id, started_at desc, run_id);

create trigger task_reconciliation_run_no_update_delete before update or delete on task_reconciliation_run
    for each row execute function rte_reject_change();
create trigger task_reconciliation_run_no_truncate before truncate on task_reconciliation_run
    for each statement execute function rte_reject_change();

-- Новые события append-only аудита.
alter table task_audit_event drop constraint task_audit_event_type_check;
alter table task_audit_event add constraint task_audit_event_type_check check (event_type in (
    'TASK_CREATED', 'DELIVERY_ATTEMPT_STARTED', 'DELIVERY_ACKNOWLEDGED', 'DELIVERY_RETRY_SCHEDULED',
    'DELIVERY_PARKED', 'DELIVERY_LEASE_RECOVERED', 'MANUAL_RETRY_REQUESTED',
    'RESULT_FIRST_ACCEPTED', 'RESULT_MESSAGE_ACCEPTED', 'EXECUTION_CONFIRMED', 'RESULT_DUPLICATE_RECEIVED',
    'RESULT_CONFLICT_RECEIVED', 'INCIDENT_OPENED', 'INCIDENT_REOPENED', 'INCIDENT_AUTO_CLOSED',
    'INCIDENT_RESOLVED_WITHOUT_RESULT', 'RECONCILIATION_RUN'));
create unique index task_audit_event_confirmed_once_uk on task_audit_event (task_id)
    where event_type = 'EXECUTION_CONFIRMED';
create unique index task_audit_event_first_result_once_uk on task_audit_event (task_id)
    where event_type = 'RESULT_FIRST_ACCEPTED';
