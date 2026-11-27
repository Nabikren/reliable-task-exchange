-- C04R1: терминальный исход result callback для постоянного/протокольного отказа получателя.
-- V1/V2 не изменяются. Отправка, получившая permanent HTTP-статус (3xx, 4xx кроме 408/425/429), переходит в
-- PARKED и автоматически больше не отправляется; её send-attempt завершается исходом REJECTED.

alter table ext_result_dispatch add column parked_at timestamptz;

alter table ext_result_dispatch drop constraint ext_result_dispatch_state_check;
alter table ext_result_dispatch add constraint ext_result_dispatch_state_check
    check (state in ('PENDING', 'IN_PROGRESS', 'DELIVERED', 'PARKED'));

-- PARKED: без lease (уже обеспечивает ext_result_dispatch_lease_check), без delivered_at
-- (ext_result_dispatch_delivered_check), с моментом парковки и машинным кодом причины.
alter table ext_result_dispatch add constraint ext_result_dispatch_parked_check
    check ((state = 'PARKED') = (parked_at is not null)
           and (state <> 'PARKED' or last_error_code is not null));

comment on column ext_result_dispatch.parked_at is
    'Момент терминальной парковки после permanent/protocol отказа получателя; PARKED не возвращается в очередь';

alter table ext_result_send_attempt drop constraint ext_result_send_attempt_outcome_check;
alter table ext_result_send_attempt add constraint ext_result_send_attempt_outcome_check
    check (outcome in ('IN_PROGRESS', 'DELIVERED', 'FAILED', 'REJECTED', 'ABANDONED'));

comment on column ext_result_send_attempt.outcome is
    'DELIVERED — 2xx; FAILED — временный сбой, будет повтор; REJECTED — постоянный отказ, отправка PARKED; '
    'ABANDONED — истекла lease';
