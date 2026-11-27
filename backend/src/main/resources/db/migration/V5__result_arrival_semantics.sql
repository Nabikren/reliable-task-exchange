-- C05R1: точная семантика порядка получения результатов. V1–V4 не изменяются.
--
-- arrival_seq назначается первым действием транзакции приёма, а логическое сообщение создаёт та транзакция,
-- которая первой прошла сериализацию по messageId. При обратном порядке commit это может быть receipt с бОльшим
-- arrival_seq, поэтому колонка V4 first_arrival_seq не гарантировала «первое получение». Она переименована в
-- created_by_arrival_seq (receipt, создавший логическое сообщение); самое раннее получение вычисляется как
-- min(arrival_seq) по receipt этого messageId с исходом ACCEPTED/DUPLICATE.

alter table task_result_message rename column first_arrival_seq to created_by_arrival_seq;
alter table task_result_message rename constraint task_result_message_first_uk to task_result_message_created_by_uk;
alter index task_result_message_task_idx rename to task_result_message_task_created_idx;

comment on column task_result_message.created_by_arrival_seq is
    'arrival_seq receipt, который создал логическое сообщение (первым прошёл сериализацию по messageId); '
    'не обязательно наименьший arrival_seq этого messageId';

-- current/confirmed arrival_seq проекции всегда указывают на сохранённый receipt (в том числе DUPLICATE).
alter table task_result_state
    add constraint task_result_state_current_receipt_fk
        foreign key (current_arrival_seq) references task_result_receipt (arrival_seq),
    add constraint task_result_state_confirmed_receipt_fk
        foreign key (confirmed_arrival_seq) references task_result_receipt (arrival_seq);

comment on column task_result_state.current_arrival_seq is
    'arrival_seq последнего по порядку получения валидного вхождения (ACCEPTED или DUPLICATE) текущего сообщения';

-- Инцидент может закрыться подтверждённым исполнением (C05R1): close_code EXECUTION_CONFIRMED.
comment on column task_incident.close_code is
    'DELIVERY_ACCEPTED | EXECUTION_CONFIRMED (AUTO_CLOSED) или OPERATOR_RESOLVED (RESOLVED_WITHOUT_RESULT)';
