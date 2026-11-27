package com.reliabletaskexchange.backend.delivery;

import com.reliabletaskexchange.backend.task.AuditEventType;
import com.reliabletaskexchange.backend.task.OutboxStatus;
import com.reliabletaskexchange.backend.task.TaskStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** JDBC-доступ к outbox, попыткам и операционным действиям. Вызывается внутри коротких транзакций. */
@Repository
public class DeliveryRepository {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Кандидат на захват: строка outbox, заблокированная {@code for update skip locked}. */
    public record ClaimCandidate(long outboxId, UUID taskId, UUID businessKey, int attemptCount,
            boolean manualRetryPending, int schemaVersion, String title, String description) {
    }

    /** Строка с истёкшей lease. */
    public record ExpiredLease(long outboxId, UUID taskId, UUID leaseToken, String lockedBy, int attemptCount) {
    }

    public record OpenAttempt(UUID attemptId, int attemptNumber) {
    }

    public record OutboxLock(long outboxId, OutboxStatus status) {
    }

    public record OperatorAction(UUID taskId, int fingerprintVersion, String fingerprint, String previousStatus,
            Instant scheduledAt) {
    }

    public record AttemptRow(UUID attemptId, int attemptNumber, String triggerType, AttemptOutcome outcome,
            String workerId, Instant startedAt, Instant finishedAt, Integer httpStatus, String errorCode,
            String errorDetail) {
    }

    private final JdbcClient jdbc;

    public DeliveryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // --- захват -----------------------------------------------------------------------------------------

    public Optional<ClaimCandidate> lockNextReady(Instant now) {
        return jdbc.sql("""
                select o.outbox_id, o.task_id, o.business_key, o.attempt_count, o.manual_retry_pending,
                       o.schema_version, t.title, t.description
                from task_outbox o join task t on t.task_id = o.task_id
                where o.status = 'PENDING' and o.available_at <= :now
                order by o.available_at, o.outbox_id
                limit 1
                for update of o skip locked
                """)
                .param("now", odt(now))
                .query((rs, n) -> new ClaimCandidate(rs.getLong("outbox_id"), rs.getObject("task_id", UUID.class),
                        rs.getObject("business_key", UUID.class), rs.getInt("attempt_count"),
                        rs.getBoolean("manual_retry_pending"), rs.getInt("schema_version"), rs.getString("title"),
                        rs.getString("description")))
                .optional();
    }

    public void markInProgress(long outboxId, UUID leaseToken, String workerId, Instant lockedUntil,
            int attemptCount, Instant now) {
        int updated = jdbc.sql("""
                update task_outbox
                set status = 'IN_PROGRESS', lease_token = :leaseToken, locked_by = :workerId,
                    locked_until = :lockedUntil, attempt_count = :attemptCount, manual_retry_pending = false,
                    updated_at = :now
                where outbox_id = :outboxId and status = 'PENDING'
                """)
                .param("leaseToken", leaseToken)
                .param("workerId", workerId)
                .param("lockedUntil", odt(lockedUntil))
                .param("attemptCount", attemptCount)
                .param("now", odt(now))
                .param("outboxId", outboxId)
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Locked outbox row changed unexpectedly");
        }
    }

    public void insertAttempt(UUID attemptId, ClaimCandidate c, int attemptNumber, String trigger, UUID leaseToken,
            String workerId, Instant now) {
        jdbc.sql("""
                insert into task_delivery_attempt
                    (attempt_id, outbox_id, task_id, business_key, attempt_number, trigger_type, outcome,
                     lease_token, worker_id, started_at)
                values (:attemptId, :outboxId, :taskId, :businessKey, :attemptNumber, :trigger, 'IN_PROGRESS',
                        :leaseToken, :workerId, :now)
                """)
                .param("attemptId", attemptId)
                .param("outboxId", c.outboxId())
                .param("taskId", c.taskId())
                .param("businessKey", c.businessKey())
                .param("attemptNumber", attemptNumber)
                .param("trigger", trigger)
                .param("leaseToken", leaseToken)
                .param("workerId", workerId)
                .param("now", odt(now))
                .update();
    }

    // --- восстановление lease ---------------------------------------------------------------------------

    public List<ExpiredLease> lockExpiredLeases(Instant now, int limit) {
        return jdbc.sql("""
                select outbox_id, task_id, lease_token, locked_by, attempt_count
                from task_outbox
                where status = 'IN_PROGRESS' and locked_until < :now
                order by locked_until, outbox_id
                limit :limit
                for update skip locked
                """)
                .param("now", odt(now))
                .param("limit", limit)
                .query((rs, n) -> new ExpiredLease(rs.getLong("outbox_id"), rs.getObject("task_id", UUID.class),
                        rs.getObject("lease_token", UUID.class), rs.getString("locked_by"), rs.getInt("attempt_count")))
                .list();
    }

    public Optional<OpenAttempt> findOpenAttempt(UUID leaseToken) {
        return jdbc.sql("""
                select attempt_id, attempt_number from task_delivery_attempt
                where lease_token = :leaseToken and outcome = 'IN_PROGRESS'
                """)
                .param("leaseToken", leaseToken)
                .query((rs, n) -> new OpenAttempt(rs.getObject("attempt_id", UUID.class), rs.getInt("attempt_number")))
                .optional();
    }

    // --- завершение (CAS по outbox_id + lease_token) ----------------------------------------------------

    /**
     * Завершает попытку, если она всё ещё открыта. Возвращает {@code false}, если попытка уже завершена
     * (например, восстановлена как ABANDONED_UNKNOWN).
     */
    public boolean finishAttempt(UUID attemptId, UUID leaseToken, AttemptOutcome outcome, Integer httpStatus,
            String errorCode, String errorDetail, Instant now) {
        return jdbc.sql("""
                update task_delivery_attempt
                set outcome = :outcome, finished_at = :now, http_status = :httpStatus,
                    error_code = :errorCode, error_detail = :errorDetail
                where attempt_id = :attemptId and lease_token = :leaseToken and outcome = 'IN_PROGRESS'
                """)
                .param("outcome", outcome.name())
                .param("now", odt(now))
                .param("httpStatus", httpStatus)
                .param("errorCode", errorCode)
                .param("errorDetail", truncate(errorDetail))
                .param("attemptId", attemptId)
                .param("leaseToken", leaseToken)
                .update() == 1;
    }

    /** CAS: освобождает lease только у текущего владельца. {@code false} — lease устарела. */
    public boolean releaseLease(long outboxId, UUID leaseToken, OutboxStatus newStatus, Instant availableAt,
            String errorCode, String errorDetail, Instant now) {
        return jdbc.sql("""
                update task_outbox
                set status = :status, lease_token = null, locked_by = null, locked_until = null,
                    available_at = coalesce(:availableAt, available_at),
                    last_error_code = :errorCode, last_error_detail = :errorDetail,
                    acknowledged_at = case when :status = 'ACKNOWLEDGED' then :now else null end,
                    updated_at = :now
                where outbox_id = :outboxId and lease_token = :leaseToken and status = 'IN_PROGRESS'
                """)
                .param("status", newStatus.name())
                .param("availableAt", availableAt == null ? null : odt(availableAt), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("errorCode", errorCode)
                .param("errorDetail", truncate(errorDetail))
                .param("now", odt(now))
                .param("outboxId", outboxId)
                .param("leaseToken", leaseToken)
                .update() == 1;
    }

    public void updateTaskStatus(UUID taskId, TaskStatus status, Instant now) {
        jdbc.sql("update task set status = :status, updated_at = :now where task_id = :taskId and status <> :status")
                .param("status", status.name())
                .param("now", odt(now))
                .param("taskId", taskId)
                .update();
    }

    // --- ручной повтор ----------------------------------------------------------------------------------

    public Optional<OutboxLock> lockOutboxByTask(UUID taskId) {
        return jdbc.sql("select outbox_id, status from task_outbox where task_id = :taskId for update")
                .param("taskId", taskId)
                .query((rs, n) -> new OutboxLock(rs.getLong("outbox_id"), OutboxStatus.valueOf(rs.getString("status"))))
                .optional();
    }

    public Optional<OperatorAction> findOperatorAction(long operatorId, String key) {
        return jdbc.sql("""
                select task_id, fingerprint_version, request_fingerprint, previous_status, scheduled_at
                from task_operator_action where operator_id = :operatorId and idempotency_key = :key
                """)
                .param("operatorId", operatorId)
                .param("key", key)
                .query((rs, n) -> new OperatorAction(rs.getObject("task_id", UUID.class),
                        rs.getInt("fingerprint_version"), rs.getString("request_fingerprint"),
                        rs.getString("previous_status"), instant(rs, "scheduled_at")))
                .optional();
    }

    public boolean insertOperatorAction(long operatorId, String key, UUID taskId, int fingerprintVersion,
            String fingerprint, String reason, OutboxStatus previousStatus, Instant now) {
        return jdbc.sql("""
                insert into task_operator_action
                    (operator_id, idempotency_key, action_type, task_id, fingerprint_version, request_fingerprint,
                     reason, previous_status, scheduled_at, created_at)
                values (:operatorId, :key, 'MANUAL_RETRY', :taskId, :version, :fingerprint, :reason,
                        :previousStatus, :now, :now)
                on conflict (operator_id, idempotency_key) do nothing
                """)
                .param("operatorId", operatorId)
                .param("key", key)
                .param("taskId", taskId)
                .param("version", fingerprintVersion)
                .param("fingerprint", fingerprint)
                .param("reason", reason)
                .param("previousStatus", previousStatus.name())
                .param("now", odt(now))
                .update() == 1;
    }

    public void scheduleManualRetry(long outboxId, Instant now) {
        jdbc.sql("""
                update task_outbox
                set status = 'PENDING', available_at = :now, manual_retry_pending = true, updated_at = :now
                where outbox_id = :outboxId and status in ('PENDING', 'PARKED')
                """)
                .param("now", odt(now))
                .param("outboxId", outboxId)
                .update();
    }

    // --- аудит и чтение ---------------------------------------------------------------------------------

    public void insertAudit(UUID taskId, AuditEventType type, Long actorUserId, String actorRole,
            Map<String, Object> details, Instant now) {
        jdbc.sql("""
                insert into task_audit_event (task_id, event_type, actor_user_id, actor_role, occurred_at, details)
                values (:taskId, :type, :actorUserId, :actorRole, :now, cast(:details as jsonb))
                """)
                .param("taskId", taskId)
                .param("type", type.name())
                .param("actorUserId", actorUserId, java.sql.Types.BIGINT)
                .param("actorRole", actorRole)
                .param("now", odt(now))
                .param("details", JSON.writeValueAsString(details))
                .update();
    }

    public List<AttemptRow> listAttempts(UUID taskId) {
        return jdbc.sql("""
                select attempt_id, attempt_number, trigger_type, outcome, worker_id, started_at, finished_at,
                       http_status, error_code, error_detail
                from task_delivery_attempt where task_id = :taskId order by attempt_number
                """)
                .param("taskId", taskId)
                .query((rs, n) -> new AttemptRow(rs.getObject("attempt_id", UUID.class), rs.getInt("attempt_number"),
                        rs.getString("trigger_type"), AttemptOutcome.valueOf(rs.getString("outcome")),
                        rs.getString("worker_id"), instant(rs, "started_at"), nullableInstant(rs, "finished_at"),
                        rs.getObject("http_status", Integer.class), rs.getString("error_code"),
                        rs.getString("error_detail")))
                .list();
    }

    private static String truncate(String value) {
        return value == null || value.length() <= 300 ? value : value.substring(0, 300);
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static Instant nullableInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
