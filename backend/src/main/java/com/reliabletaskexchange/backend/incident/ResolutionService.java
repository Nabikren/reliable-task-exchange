package com.reliabletaskexchange.backend.incident;

import com.reliabletaskexchange.backend.delivery.DeliveryRepository;
import com.reliabletaskexchange.backend.delivery.DeliveryRepository.OutboxLock;
import com.reliabletaskexchange.backend.incident.IncidentRepository.IncidentRow;
import com.reliabletaskexchange.backend.incident.IncidentRepository.ResolutionAction;
import com.reliabletaskexchange.backend.result.ResultInboxRepository;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.task.AuditEventType;
import com.reliabletaskexchange.backend.task.RequestFingerprint;
import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Операторское «закрыть без результата» (resolve-without-result). Закрывает операционный инцидент (очередь
 * внимания), но <strong>не</strong> устанавливает факт исполнения и не включает задание в отчёт выполненных.
 * Поздний настоящий {@code COMPLETED} после закрытия принимается и подтверждает исполнение.
 *
 * <p>Сериализация — в PostgreSQL: блокировка строки outbox (как у ручного повтора и завершения попытки
 * worker), затем строки задания (как у приёма результата), затем открытого инцидента. Идемпотентность — по
 * {@code (operator, Idempotency-Key)} в общем реестре операторских действий с отпечатком задания, типа действия
 * и причины.
 */
@Service
public class ResolutionService {

    private static final Logger log = LoggerFactory.getLogger(ResolutionService.class);
    public static final String ACTION_TYPE = "RESOLVE_WITHOUT_RESULT";

    public enum Outcome {
        RESOLVED,
        REPLAYED
    }

    public record Result(Outcome outcome, UUID taskId, long incidentId, int generation, String previousState,
            String newState, Instant resolvedAt) {
    }

    private final DeliveryRepository delivery;
    private final ResultInboxRepository results;
    private final IncidentRepository incidents;
    private final Clock clock;

    public ResolutionService(DeliveryRepository delivery, ResultInboxRepository results, IncidentRepository incidents,
            Clock clock) {
        this.delivery = delivery;
        this.results = results;
        this.incidents = incidents;
        this.clock = clock;
    }

    @Transactional
    public Result resolve(AuthenticatedUser operator, UUID taskId, String idempotencyKey, String reason) {
        String fingerprint = RequestFingerprint.operatorResolve(1, taskId, reason);
        String keyRef = RequestFingerprint.reference(idempotencyKey);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        OutboxLock outbox = delivery.lockOutboxByTask(taskId).orElse(null);
        var existing = incidents.findAction(operator.id(), idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), fingerprint, keyRef, operator);
        }
        if (outbox == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, ErrorCode.TASK_NOT_FOUND, "Task not found");
        }
        results.lockTask(taskId);
        if (results.findState(taskId).map(s -> s.confirmedMessageId() != null).orElse(false)) {
            throw new ApiException(HttpStatus.CONFLICT, ErrorCode.EXECUTION_ALREADY_CONFIRMED,
                    "Execution is already confirmed by an external result; nothing to resolve");
        }
        IncidentRow open = incidents.findOpenForUpdate(taskId).orElseThrow(() -> new ApiException(
                HttpStatus.CONFLICT, ErrorCode.NO_OPEN_INCIDENT, "The task has no open incident"));

        if (!incidents.insertResolutionAction(operator.id(), idempotencyKey, taskId, fingerprint, reason,
                outbox.status().name(), open.incidentId(), now)) {
            ResolutionAction winner = incidents.findAction(operator.id(), idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("Operator action vanished after conflict"));
            return replay(winner, fingerprint, keyRef, operator);
        }
        if (!incidents.close(open.incidentId(), "RESOLVED_WITHOUT_RESULT", operator.id(), reason,
                "OPERATOR_RESOLVED", now)) {
            throw new IllegalStateException("Open incident changed while locked");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("incidentId", open.incidentId());
        details.put("generation", open.generation());
        details.put("reason", reason);
        details.put("previousState", "OPEN");
        details.put("newState", "RESOLVED_WITHOUT_RESULT");
        details.put("deliveryStatus", outbox.status().name());
        details.put("executionConfirmed", false);
        details.put("actionKeyRef", keyRef);
        delivery.insertAudit(taskId, AuditEventType.INCIDENT_RESOLVED_WITHOUT_RESULT, operator.id(),
                operator.role().name(), details, now);
        log.info("Incident resolved without result taskId={} incidentId={} generation={} operatorId={} actionKeyRef={}",
                taskId, open.incidentId(), open.generation(), operator.id(), keyRef);
        return new Result(Outcome.RESOLVED, taskId, open.incidentId(), open.generation(), "OPEN",
                "RESOLVED_WITHOUT_RESULT", now);
    }

    private Result replay(ResolutionAction action, String fingerprint, String keyRef, AuthenticatedUser operator) {
        if (!ACTION_TYPE.equals(action.actionType()) || action.fingerprintVersion() != 1
                || !action.fingerprint().equals(fingerprint)) {
            log.info("Operator action key reused with different request operatorId={} actionKeyRef={}", operator.id(),
                    keyRef);
            throw new ApiException(HttpStatus.CONFLICT, ErrorCode.OPERATOR_ACTION_KEY_REUSED,
                    "Idempotency-Key was already used for a different operator action");
        }
        IncidentRow incident = incidents.findById(action.incidentId())
                .orElseThrow(() -> new IllegalStateException("Resolved incident vanished"));
        return new Result(Outcome.REPLAYED, action.taskId(), incident.incidentId(), incident.generation(), "OPEN",
                "RESOLVED_WITHOUT_RESULT", action.resolvedAt());
    }
}
