package com.reliabletaskexchange.backend.result;

import com.reliabletaskexchange.backend.delivery.DeliveryRepository;
import com.reliabletaskexchange.backend.incident.IncidentLifecycle;
import com.reliabletaskexchange.backend.result.ResultInboxRepository.MessageRow;
import com.reliabletaskexchange.backend.result.ResultInboxRepository.RawReceipt;
import com.reliabletaskexchange.backend.result.ResultInboxRepository.StateRow;
import com.reliabletaskexchange.backend.result.ResultInboxRepository.TaskKey;
import com.reliabletaskexchange.backend.task.AuditEventType;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Приём одного HTTP-вызова callback результата — одна транзакция PostgreSQL:
 *
 * <ol>
 *   <li>первым действием берётся {@code arrival_seq} (порядок получения backend, не порядок commit);</li>
 *   <li>для валидного сообщения — advisory-блокировка messageId (все вызовы одного messageId, в том числе для
 *       разных заданий, сериализуются) и блокировка строки задания;</li>
 *   <li>сохраняется append-only receipt с исходом, затем — при новом messageId — логическое сообщение;</li>
 *   <li>проекция результата меняет текущее сообщение только на больший {@code arrival_seq}; любой валидный
 *       {@code COMPLETED} монотонно устанавливает подтверждённое исполнение.</li>
 * </ol>
 *
 * Невалидные, слишком большие, неизвестные и конфликтующие вызовы тоже сохраняются как receipt, но не создают
 * ни логического сообщения, ни факта исполнения.
 */
@Service
public class ResultInboxService {

    private static final Logger log = LoggerFactory.getLogger(ResultInboxService.class);
    private static final String SYSTEM = "SYSTEM";

    /** Итог приёма для HTTP-ответа. */
    public record Ingested(long arrivalSeq, ResultOutcome outcome, String errorField, UUID messageId,
            boolean becameCurrent, boolean confirmedNow) {
    }

    private final ResultInboxRepository repository;
    private final DeliveryRepository audit;
    private final IncidentLifecycle incidents;
    private final Clock clock;
    private final ResultArrivalProbe probe;

    public ResultInboxService(ResultInboxRepository repository, DeliveryRepository audit, IncidentLifecycle incidents,
            Clock clock, ResultArrivalProbe probe) {
        this.repository = repository;
        this.audit = audit;
        this.incidents = incidents;
        this.clock = clock;
        this.probe = probe;
    }

    @Transactional
    public Ingested ingest(RawReceipt raw, IncomingResult.Parsed parsed) {
        long arrivalSeq = repository.nextArrivalSeq();
        probe.afterArrivalSeq(arrivalSeq);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (parsed.valid() == null) {
            repository.insertReceipt(arrivalSeq, now, raw, parsed.rejection(), parsed.field(), null, null);
            log.info("Result receipt rejected arrivalSeq={} outcome={} field={} bytes={} truncated={}", arrivalSeq,
                    parsed.rejection(), parsed.field(), raw.observedBytes(), raw.truncated());
            return new Ingested(arrivalSeq, parsed.rejection(), parsed.field(), null, false, false);
        }

        IncomingResult.Valid valid = parsed.valid();
        repository.lockMessageId(valid.messageId());
        Optional<TaskKey> task = repository.findTaskByBusinessKey(valid.businessKey());
        task.ifPresent(t -> repository.lockTask(t.taskId()));

        Optional<MessageRow> existing = repository.findMessage(valid.messageId());
        if (existing.isPresent()) {
            return repeated(arrivalSeq, now, raw, valid, existing.get(), task.map(TaskKey::taskId).orElse(null));
        }
        if (task.isEmpty()) {
            repository.insertReceipt(arrivalSeq, now, raw, ResultOutcome.UNKNOWN_BUSINESS_KEY, "businessKey", valid,
                    null);
            log.info("Result receipt for unknown businessKey arrivalSeq={} businessKey={} messageId={}", arrivalSeq,
                    valid.businessKey(), valid.messageId());
            return new Ingested(arrivalSeq, ResultOutcome.UNKNOWN_BUSINESS_KEY, "businessKey", valid.messageId(),
                    false, false);
        }

        UUID taskId = task.get().taskId();
        repository.insertReceipt(arrivalSeq, now, raw, ResultOutcome.ACCEPTED, null, valid, taskId);
        repository.insertMessage(valid, taskId, arrivalSeq, now);

        boolean completed = "COMPLETED".equals(valid.resultStatus());
        Optional<StateRow> state = repository.findState(taskId);
        boolean becameCurrent;
        boolean confirmedNow;
        if (state.isEmpty()) {
            becameCurrent = true;
            confirmedNow = completed;
            repository.insertState(taskId, valid, arrivalSeq, confirmedNow, now);
        } else {
            becameCurrent = arrivalSeq > state.get().currentArrivalSeq();
            confirmedNow = completed && state.get().confirmedMessageId() == null;
            if ((becameCurrent || confirmedNow)
                    && !repository.updateState(state.get(), valid, arrivalSeq, becameCurrent, confirmedNow, now)) {
                // Строка задания заблокирована, поэтому устаревшая версия означает нарушение инварианта:
                // транзакция откатывается, отправитель получит 5xx и повторит.
                throw new IllegalStateException("Result projection changed concurrently");
            }
        }

        Map<String, Object> details = details(
                "messageId", valid.messageId().toString(),
                "arrivalSeq", arrivalSeq,
                "resultStatus", valid.resultStatus(),
                "externalCreatedAt", valid.externalCreatedAt().toString(),
                "becameCurrent", becameCurrent);
        audit.insertAudit(taskId, state.isEmpty() ? AuditEventType.RESULT_FIRST_ACCEPTED
                : AuditEventType.RESULT_MESSAGE_ACCEPTED, null, SYSTEM, details, now);
        if (confirmedNow) {
            audit.insertAudit(taskId, AuditEventType.EXECUTION_CONFIRMED, null, SYSTEM, details(
                    "messageId", valid.messageId().toString(),
                    "arrivalSeq", arrivalSeq,
                    "confirmedAt", now.toString()), now);
            // Подтверждённое исполнение завершает открытый операционный инцидент (C05R1).
            incidents.onExecutionConfirmed(taskId, valid.messageId(), arrivalSeq, now);
        }
        log.info("Result accepted taskId={} businessKey={} messageId={} arrivalSeq={} resultStatus={} becameCurrent={}"
                        + " confirmedNow={}", taskId, valid.businessKey(), valid.messageId(), arrivalSeq,
                valid.resultStatus(), becameCurrent, confirmedNow);
        return new Ingested(arrivalSeq, ResultOutcome.ACCEPTED, null, valid.messageId(), becameCurrent, confirmedNow);
    }

    private Ingested repeated(long arrivalSeq, Instant now, RawReceipt raw, IncomingResult.Valid valid,
            MessageRow existing, UUID incomingTaskId) {
        boolean duplicate = existing.fingerprint().equals(valid.fingerprint());
        ResultOutcome outcome = duplicate ? ResultOutcome.DUPLICATE : ResultOutcome.MESSAGE_ID_CONFLICT;
        UUID receiptTask = duplicate ? existing.taskId() : incomingTaskId;
        repository.insertReceipt(arrivalSeq, now, raw, outcome, duplicate ? null : "messageId", valid, receiptTask);
        // Точный дубль — новое валидное вхождение того же логического сообщения: участвует в порядке получения
        // (может стать текущим), но не создаёт ни сообщения, ни повторного подтверждения. Конфликт текущим не
        // становится.
        boolean becameCurrent = false;
        if (duplicate) {
            StateRow state = repository.findState(existing.taskId())
                    .orElseThrow(() -> new IllegalStateException("Result projection missing for accepted message"));
            becameCurrent = arrivalSeq > state.currentArrivalSeq();
            if (becameCurrent && !repository.updateState(state, valid, arrivalSeq, true, false, now)) {
                throw new IllegalStateException("Result projection changed concurrently");
            }
        }
        UUID auditTask = incomingTaskId != null ? incomingTaskId : existing.taskId();
        audit.insertAudit(auditTask, duplicate ? AuditEventType.RESULT_DUPLICATE_RECEIVED
                : AuditEventType.RESULT_CONFLICT_RECEIVED, null, SYSTEM, details(
                "messageId", valid.messageId().toString(),
                "arrivalSeq", arrivalSeq,
                "createdByArrivalSeq", existing.createdByArrivalSeq(),
                "becameCurrent", duplicate ? becameCurrent : null), now);
        log.info("Result receipt repeated messageId arrivalSeq={} outcome={} taskId={} messageId={} becameCurrent={}",
                arrivalSeq, outcome, auditTask, valid.messageId(), becameCurrent);
        return new Ingested(arrivalSeq, outcome, duplicate ? null : "messageId", valid.messageId(), becameCurrent,
                false);
    }

    private static Map<String, Object> details(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            if (keyValues[i + 1] != null) {
                map.put((String) keyValues[i], keyValues[i + 1]);
            }
        }
        return map;
    }
}
