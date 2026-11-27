-- C05R2: backfill состояний, созданных до C05R1. V1–V5 не изменяются.
--
-- В V4 подтверждённое исполнение (task_result_state.confirmed_at is not null) могло сосуществовать с открытым
-- инцидентом (task_incident.state = 'OPEN'): закрыть его оператором нельзя (исполнение уже подтверждено), а runtime
-- C05R1 такие строки не создаёт, но и не исправляет. Каждый такой инцидент закрывается так же, как это делает
-- runtime при первом подтверждении: AUTO_CLOSED с close_code EXECUTION_CONFIRMED, closed_by/close_reason — null,
-- closed_at = greatest(opened_at, confirmed_at). Изменение объясняет append-only событие INCIDENT_AUTO_CLOSED с
-- признаком migrationBackfill. Доставка, задание и факт результата не меняются; RESOLVED_WITHOUT_RESULT, уже
-- AUTO_CLOSED и OPEN без подтверждения не затрагиваются. Закрытие проходит через guard-триггер task_incident
-- (разрешено однократное закрытие OPEN); повторный запуск ничего не находит.

with closed as (
    update task_incident i
    set state = 'AUTO_CLOSED',
        closed_at = greatest(i.opened_at, r.confirmed_at),
        close_code = 'EXECUTION_CONFIRMED'
    from task_result_state r
    where r.task_id = i.task_id
      and i.state = 'OPEN'
      and r.confirmed_at is not null
    returning i.incident_id, i.task_id, i.generation, i.closed_at, r.confirmed_message_id, r.confirmed_arrival_seq
)
insert into task_audit_event (task_id, event_type, actor_user_id, actor_role, occurred_at, details)
select c.task_id, 'INCIDENT_AUTO_CLOSED', null, 'SYSTEM', c.closed_at,
       jsonb_build_object(
           'incidentId', c.incident_id,
           'generation', c.generation,
           'previousState', 'OPEN',
           'newState', 'AUTO_CLOSED',
           'closeCode', 'EXECUTION_CONFIRMED',
           'messageId', c.confirmed_message_id::text,
           'arrivalSeq', c.confirmed_arrival_seq,
           'migrationBackfill', true,
           'migration', 'V6__close_legacy_confirmed_incidents')
from closed c
order by c.incident_id;
