package com.reliabletaskexchange.backend.delivery;

import com.reliabletaskexchange.backend.delivery.DeliveryRepository.ClaimCandidate;
import com.reliabletaskexchange.backend.delivery.DeliveryRepository.ExpiredLease;
import com.reliabletaskexchange.backend.delivery.DeliveryRepository.OpenAttempt;
import com.reliabletaskexchange.backend.task.AuditEventType;
import com.reliabletaskexchange.backend.task.OutboxStatus;
import com.reliabletaskexchange.backend.task.TaskStatus;
import com.reliabletaskexchange.backend.incident.IncidentLifecycle;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Короткие транзакции worker. Ни один метод не выполняет сетевых вызовов: HTTP-отправка происходит между
 * {@link #claimNext} и {@link #complete} без открытой транзакции.
 */
@Service
public class DeliveryTransactions {

    private static final Logger log = LoggerFactory.getLogger(DeliveryTransactions.class);
    static final String SYSTEM_ROLE = "SYSTEM";

    /** Захваченная запись: всё, что нужно для отправки и CAS-завершения. */
    public record Claim(long outboxId, UUID taskId, UUID businessKey, UUID attemptId, UUID leaseToken,
            int attemptNumber, String trigger, String workerId, Instant lockedUntil,
            ExternalTaskClient.DeliveryRequest request) {
    }

    /** Завершение отвергнуто: lease уже не принадлежит этому захвату. */
    public static class StaleLeaseException extends RuntimeException {
        public StaleLeaseException(String message) {
            super(message);
        }
    }

    private final DeliveryRepository repository;
    private final DeliveryProperties properties;
    private final RetryBackoff backoff;
    private final DeliveryRandom random;
    private final Clock clock;
    private final IncidentLifecycle incidents;

    public DeliveryTransactions(DeliveryRepository repository, DeliveryProperties properties, DeliveryRandom random,
            Clock clock, IncidentLifecycle incidents) {
        this.repository = repository;
        this.incidents = incidents;
        this.properties = properties;
        this.backoff = new RetryBackoff(properties.backoff());
        this.random = random;
        this.clock = clock;
    }

    /**
     * Возвращает истёкшие lease в {@code PENDING}. Незавершённая попытка становится {@code ABANDONED_UNKNOWN}:
     * процесс мог упасть как до, так и после HTTP-отправки. Следующая отправка получит новый attempt_id.
     */
    @Transactional
    public int recoverExpiredLeases(int limit) {
        Instant now = now();
        List<ExpiredLease> expired = repository.lockExpiredLeases(now, limit);
        for (ExpiredLease lease : expired) {
            Optional<OpenAttempt> open = repository.findOpenAttempt(lease.leaseToken());
            open.ifPresent(a -> repository.finishAttempt(a.attemptId(), lease.leaseToken(),
                    AttemptOutcome.ABANDONED_UNKNOWN, null, "LEASE_EXPIRED",
                    "Lease expired before the attempt was completed; the request may have been sent", now));
            Instant next = now.plus(backoff.delay(Math.max(1, lease.attemptCount()), random.nextUnit()));
            boolean released = repository.releaseLease(lease.outboxId(), lease.leaseToken(), OutboxStatus.PENDING, next,
                    "LEASE_EXPIRED", "Lease of " + lease.lockedBy() + " expired", now);
            if (!released) {
                throw new IllegalStateException("Locked expired lease changed unexpectedly");
            }
            Map<String, Object> details = details(
                    "attemptId", open.map(a -> a.attemptId().toString()).orElse(null),
                    "attemptNumber", open.map(OpenAttempt::attemptNumber).orElse(null),
                    "leaseToken", lease.leaseToken().toString(),
                    "lockedBy", lease.lockedBy(),
                    "outcome", AttemptOutcome.ABANDONED_UNKNOWN.name(),
                    "nextAttemptAt", next.toString());
            repository.insertAudit(lease.taskId(), AuditEventType.DELIVERY_LEASE_RECOVERED, null, SYSTEM_ROLE, details,
                    now);
            log.warn("Delivery lease recovered taskId={} outboxId={} lockedBy={} nextAttemptAt={}", lease.taskId(),
                    lease.outboxId(), lease.lockedBy(), next);
        }
        return expired.size();
    }

    /** Захватывает одну готовую запись: lease, новая попытка с новым attempt_id и аудит — в одной транзакции. */
    @Transactional
    public Optional<Claim> claimNext(String workerId) {
        Instant now = now();
        Optional<ClaimCandidate> candidate = repository.lockNextReady(now);
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        ClaimCandidate c = candidate.get();
        UUID leaseToken = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        int attemptNumber = c.attemptCount() + 1;
        String trigger = c.manualRetryPending() ? "MANUAL" : "AUTOMATIC";
        Instant lockedUntil = now.plus(properties.leaseDuration());

        repository.markInProgress(c.outboxId(), leaseToken, workerId, lockedUntil, attemptNumber, now);
        repository.insertAttempt(attemptId, c, attemptNumber, trigger, leaseToken, workerId, now);
        repository.insertAudit(c.taskId(), AuditEventType.DELIVERY_ATTEMPT_STARTED, null, SYSTEM_ROLE, details(
                "attemptId", attemptId.toString(),
                "attemptNumber", attemptNumber,
                "trigger", trigger,
                "workerId", workerId,
                "leaseToken", leaseToken.toString(),
                "lockedUntil", lockedUntil.toString()), now);

        var request = new ExternalTaskClient.DeliveryRequest(c.schemaVersion(), c.taskId(), c.businessKey(), attemptId,
                c.title(), c.description());
        return Optional.of(new Claim(c.outboxId(), c.taskId(), c.businessKey(), attemptId, leaseToken, attemptNumber,
                trigger, workerId, lockedUntil, request));
    }

    /**
     * Завершает попытку с compare-and-set по {@code outbox_id + lease_token}. Если lease уже восстановлена или
     * перехвачена, бросает {@link StaleLeaseException}, и транзакция откатывается без изменений.
     */
    @Transactional
    public OutboxStatus complete(Claim claim, DeliveryResult result) {
        Instant now = now();
        AttemptOutcome outcome = result.outcome();
        OutboxStatus target;
        Instant nextAttemptAt = null;
        if (outcome == AttemptOutcome.ACKNOWLEDGED) {
            target = OutboxStatus.ACKNOWLEDGED;
        } else if (outcome.retryable()) {
            target = OutboxStatus.PENDING;
            nextAttemptAt = now.plus(backoff.delay(claim.attemptNumber(), random.nextUnit()));
        } else if (outcome.parks()) {
            target = OutboxStatus.PARKED;
        } else {
            throw new IllegalArgumentException("Outcome cannot complete an attempt: " + outcome);
        }

        boolean released = repository.releaseLease(claim.outboxId(), claim.leaseToken(), target, nextAttemptAt,
                result.errorCode(), result.errorDetail(), now);
        if (!released) {
            throw new StaleLeaseException("Lease is no longer owned by this claim");
        }
        if (!repository.finishAttempt(claim.attemptId(), claim.leaseToken(), outcome, result.httpStatus(),
                result.errorCode(), result.errorDetail(), now)) {
            throw new StaleLeaseException("Attempt is no longer open");
        }

        Map<String, Object> details = details(
                "attemptId", claim.attemptId().toString(),
                "attemptNumber", claim.attemptNumber(),
                "outcome", outcome.name(),
                "httpStatus", result.httpStatus(),
                "errorCode", result.errorCode(),
                "nextAttemptAt", nextAttemptAt == null ? null : nextAttemptAt.toString());
        switch (target) {
            case ACKNOWLEDGED -> {
                repository.updateTaskStatus(claim.taskId(), TaskStatus.DELIVERY_ACCEPTED, now);
                repository.insertAudit(claim.taskId(), AuditEventType.DELIVERY_ACKNOWLEDGED, null, SYSTEM_ROLE,
                        details, now);
                incidents.onDeliveryAcknowledged(claim.taskId(), now);
            }
            case PENDING -> repository.insertAudit(claim.taskId(), AuditEventType.DELIVERY_RETRY_SCHEDULED, null,
                    SYSTEM_ROLE, details, now);
            case PARKED -> {
                repository.updateTaskStatus(claim.taskId(), TaskStatus.DELIVERY_PROBLEM, now);
                repository.insertAudit(claim.taskId(), AuditEventType.DELIVERY_PARKED, null, SYSTEM_ROLE, details,
                        now);
                incidents.onDeliveryParked(claim.taskId(), now);
            }
            default -> throw new IllegalStateException("Unexpected target " + target);
        }
        log.info("Delivery attempt finished taskId={} attemptId={} attemptNumber={} outcome={} httpStatus={} errorCode={}",
                claim.taskId(), claim.attemptId(), claim.attemptNumber(), outcome, result.httpStatus(),
                result.errorCode());
        return target;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** Детали аудита без null-значений, в стабильном порядке. */
    static Map<String, Object> details(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            if (keyValues[i + 1] != null) {
                map.put((String) keyValues[i], keyValues[i + 1]);
            }
        }
        return map;
    }
}
