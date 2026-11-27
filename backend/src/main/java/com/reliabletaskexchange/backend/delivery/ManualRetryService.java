package com.reliabletaskexchange.backend.delivery;

import com.reliabletaskexchange.backend.delivery.DeliveryRepository.OperatorAction;
import com.reliabletaskexchange.backend.delivery.DeliveryRepository.OutboxLock;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.task.AuditEventType;
import com.reliabletaskexchange.backend.task.OutboxStatus;
import com.reliabletaskexchange.backend.task.RequestFingerprint;
import com.reliabletaskexchange.backend.task.TaskStatus;
import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ручной повтор доставки оператором. Запрос оператора не выполняет HTTP: он только делает запись outbox
 * доступной немедленно и помечает следующую попытку как MANUAL; отправку с новым attempt_id делает worker.
 *
 * <p>Порядок в транзакции: блокировка строки outbox задания (сериализует все ручные действия по заданию и
 * захват worker), проверка сохранённого действия по ключу, проверка состояния, захват ключа
 * {@code insert ... on conflict do nothing}, изменение состояния и аудит.
 */
@Service
public class ManualRetryService {

    private static final Logger log = LoggerFactory.getLogger(ManualRetryService.class);

    public enum Outcome {
        SCHEDULED,
        REPLAYED
    }

    public record Result(Outcome outcome, UUID taskId, String previousStatus, Instant scheduledAt) {
    }

    private final DeliveryRepository repository;
    private final Clock clock;

    public ManualRetryService(DeliveryRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Transactional
    public Result requestRetry(AuthenticatedUser operator, UUID taskId, String idempotencyKey, String reason) {
        String fingerprint = RequestFingerprint.operatorRetry(1, taskId, reason);
        String keyRef = RequestFingerprint.reference(idempotencyKey);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        OutboxLock outbox = repository.lockOutboxByTask(taskId).orElse(null);
        var existing = repository.findOperatorAction(operator.id(), idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), fingerprint, keyRef, operator);
        }
        if (outbox == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, ErrorCode.TASK_NOT_FOUND, "Task not found");
        }
        switch (outbox.status()) {
            case IN_PROGRESS -> throw new ApiException(HttpStatus.CONFLICT, ErrorCode.DELIVERY_IN_PROGRESS,
                    "A delivery attempt is in progress; retry is not possible now");
            case ACKNOWLEDGED -> throw new ApiException(HttpStatus.CONFLICT, ErrorCode.DELIVERY_ALREADY_ACCEPTED,
                    "The external service has already accepted this task");
            case PENDING, PARKED -> {
                // допустимо
            }
        }

        boolean claimed = repository.insertOperatorAction(operator.id(), idempotencyKey, taskId, 1, fingerprint,
                reason, outbox.status(), now);
        if (!claimed) {
            // Тот же ключ одновременно зафиксировал другой запрос (возможно, для другого задания).
            OperatorAction winner = repository.findOperatorAction(operator.id(), idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("Operator action vanished after conflict"));
            return replay(winner, fingerprint, keyRef, operator);
        }

        repository.scheduleManualRetry(outbox.outboxId(), now);
        repository.updateTaskStatus(taskId, TaskStatus.PENDING_DELIVERY, now);
        repository.insertAudit(taskId, AuditEventType.MANUAL_RETRY_REQUESTED, operator.id(), operator.role().name(),
                DeliveryTransactions.details(
                        "reason", reason,
                        "previousStatus", outbox.status().name(),
                        "actionKeyRef", keyRef,
                        "scheduledAt", now.toString()), now);
        log.info("Manual retry requested taskId={} operatorId={} previousStatus={} actionKeyRef={}", taskId,
                operator.id(), outbox.status(), keyRef);
        return new Result(Outcome.SCHEDULED, taskId, outbox.status().name(), now);
    }

    private Result replay(OperatorAction action, String fingerprint, String keyRef, AuthenticatedUser operator) {
        if (action.fingerprintVersion() != 1 || !action.fingerprint().equals(fingerprint)) {
            log.info("Operator action key reused with different request operatorId={} actionKeyRef={}", operator.id(),
                    keyRef);
            throw new ApiException(HttpStatus.CONFLICT, ErrorCode.OPERATOR_ACTION_KEY_REUSED,
                    "Idempotency-Key was already used for a different operator action");
        }
        return new Result(Outcome.REPLAYED, action.taskId(), action.previousStatus(), action.scheduledAt());
    }
}
