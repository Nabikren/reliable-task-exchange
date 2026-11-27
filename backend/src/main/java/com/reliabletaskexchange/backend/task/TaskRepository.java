package com.reliabletaskexchange.backend.task;

import com.reliabletaskexchange.backend.task.TaskRecords.AuditEventRow;
import com.reliabletaskexchange.backend.task.TaskRecords.IdempotencyRow;
import com.reliabletaskexchange.backend.task.TaskRecords.OutboxRow;
import com.reliabletaskexchange.backend.task.TaskRecords.TaskRow;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC-доступ к заданиям. Явный SQL нужен для {@code insert ... on conflict do nothing}, отложенного
 * внешнего ключа и jsonb; вызывается только внутри транзакций {@link TaskService}.
 */
@Repository
public class TaskRepository {

    private static final String TASK_COLUMNS = """
            t.task_id, t.business_key, t.initiator_id, u.username as initiator_username, t.title, t.description,
            t.status, t.created_at, t.updated_at, r.confirmed_at, cm.details as confirmed_summary,
            inc.state as incident_state
            """;

    /** Задание + проекция результата и последний инцидент (C05). */
    private static final String TASK_FROM = """
             from task t join demo_user u on u.id = t.initiator_id
             left join task_result_state r on r.task_id = t.task_id
             left join task_result_message cm on cm.message_id = r.confirmed_message_id
             left join lateral (select i.state from task_incident i where i.task_id = t.task_id
                                order by i.generation desc limit 1) inc on true
            """;

    private static final RowMapper<TaskRow> TASK_ROW = (rs, n) -> new TaskRow(
            rs.getObject("task_id", UUID.class),
            rs.getObject("business_key", UUID.class),
            rs.getLong("initiator_id"),
            rs.getString("initiator_username"),
            rs.getString("title"),
            rs.getString("description"),
            TaskStatus.valueOf(rs.getString("status")),
            instant(rs, "created_at"),
            instant(rs, "updated_at"),
            nullableInstant(rs, "confirmed_at"),
            rs.getString("confirmed_summary"),
            rs.getString("incident_state"));

    private final JdbcClient jdbc;

    public TaskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Захватывает ключ идемпотентности. Возвращает {@code false}, если запись (initiator, key) уже существует.
     * При конкурентной вставке PostgreSQL ждёт завершения транзакции-конкурента и затем пропускает строку.
     */
    public boolean claimIdempotencyKey(long initiatorId, String key, int fingerprintVersion, String fingerprint,
            UUID taskId, Instant now) {
        int inserted = jdbc.sql("""
                insert into task_idempotency
                    (initiator_id, idempotency_key, fingerprint_version, request_fingerprint, task_id, created_at)
                values (:initiatorId, :key, :version, :fingerprint, :taskId, :now)
                on conflict (initiator_id, idempotency_key) do nothing
                """)
                .param("initiatorId", initiatorId)
                .param("key", key)
                .param("version", fingerprintVersion)
                .param("fingerprint", fingerprint)
                .param("taskId", taskId)
                .param("now", odt(now))
                .update();
        return inserted == 1;
    }

    public Optional<IdempotencyRow> findIdempotency(long initiatorId, String key) {
        return jdbc.sql("""
                select fingerprint_version, request_fingerprint, task_id
                from task_idempotency where initiator_id = :initiatorId and idempotency_key = :key
                """)
                .param("initiatorId", initiatorId)
                .param("key", key)
                .query((rs, n) -> new IdempotencyRow(rs.getInt("fingerprint_version"),
                        rs.getString("request_fingerprint"), rs.getObject("task_id", UUID.class)))
                .optional();
    }

    public void insertTask(UUID taskId, UUID businessKey, long initiatorId, TaskInput input, TaskStatus status,
            Instant now) {
        jdbc.sql("""
                insert into task (task_id, business_key, initiator_id, title, description, status, created_at, updated_at)
                values (:taskId, :businessKey, :initiatorId, :title, :description, :status, :now, :now)
                """)
                .param("taskId", taskId)
                .param("businessKey", businessKey)
                .param("initiatorId", initiatorId)
                .param("title", input.title())
                .param("description", input.description())
                .param("status", status.name())
                .param("now", odt(now))
                .update();
    }

    public void insertCreatedAudit(UUID taskId, long actorUserId, String actorRole, String keyReference,
            int fingerprintVersion, Instant now) {
        jdbc.sql("""
                insert into task_audit_event (task_id, event_type, actor_user_id, actor_role, occurred_at, details)
                values (:taskId, :eventType, :actorUserId, :actorRole, :now,
                        jsonb_build_object('idempotencyKeyRef', cast(:keyRef as text),
                                           'fingerprintVersion', cast(:fingerprintVersion as integer),
                                           'status', cast(:status as text)))
                """)
                .param("taskId", taskId)
                .param("eventType", AuditEventType.TASK_CREATED.name())
                .param("actorUserId", actorUserId)
                .param("actorRole", actorRole)
                .param("now", odt(now))
                .param("keyRef", keyReference)
                .param("fingerprintVersion", fingerprintVersion)
                .param("status", TaskStatus.PENDING_DELIVERY.name())
                .update();
    }

    /** Ставит будущую доставку в outbox. Payload схемы v1 формируется в PostgreSQL из сохранённой строки task. */
    public void insertDeliveryOutbox(UUID taskId, int schemaVersion, Instant availableAt, Instant now) {
        jdbc.sql("""
                insert into task_outbox
                    (task_id, business_key, message_type, schema_version, payload, status, available_at, created_at,
                     updated_at)
                select t.task_id, t.business_key, 'TASK_DELIVERY', :schemaVersion,
                       jsonb_build_object('schemaVersion', cast(:schemaVersion as integer),
                                          'taskId', t.task_id::text,
                                          'businessKey', t.business_key::text,
                                          'title', t.title,
                                          'description', t.description),
                       :status, :availableAt, :now, :now
                from task t where t.task_id = :taskId
                """)
                .param("taskId", taskId)
                .param("schemaVersion", schemaVersion)
                .param("status", OutboxStatus.PENDING.name())
                .param("availableAt", odt(availableAt))
                .param("now", odt(now))
                .update();
    }

    public Optional<TaskRow> findTask(UUID taskId) {
        return jdbc.sql("select " + TASK_COLUMNS + TASK_FROM
                        + " where t.task_id = :taskId")
                .param("taskId", taskId)
                .query(TASK_ROW)
                .optional();
    }

    public Optional<TaskRow> findOwnTask(UUID taskId, long initiatorId) {
        return jdbc.sql("select " + TASK_COLUMNS + TASK_FROM
                        + " where t.task_id = :taskId and t.initiator_id = :initiatorId")
                .param("taskId", taskId)
                .param("initiatorId", initiatorId)
                .query(TASK_ROW)
                .optional();
    }

    public List<TaskRow> listOwnTasks(long initiatorId, int limit, long offset) {
        return jdbc.sql("select " + TASK_COLUMNS + TASK_FROM
                        + " where t.initiator_id = :initiatorId"
                        + " order by t.created_at desc, t.task_id desc limit :limit offset :offset")
                .param("initiatorId", initiatorId)
                .param("limit", limit)
                .param("offset", offset)
                .query(TASK_ROW)
                .list();
    }

    /** Отчёт выполненных: только задания инициатора с подтверждённым внешним исполнением. */
    public List<TaskRow> listCompleted(long initiatorId, int limit, long offset) {
        return jdbc.sql("select " + TASK_COLUMNS + TASK_FROM
                        + " where t.initiator_id = :initiatorId and r.confirmed_at is not null"
                        + " order by r.confirmed_at desc, t.task_id desc limit :limit offset :offset")
                .param("initiatorId", initiatorId)
                .param("limit", limit)
                .param("offset", offset)
                .query(TASK_ROW)
                .list();
    }

    public long countCompleted(long initiatorId) {
        return jdbc.sql("""
                select count(*) from task t join task_result_state r on r.task_id = t.task_id
                where t.initiator_id = :initiatorId and r.confirmed_at is not null
                """)
                .param("initiatorId", initiatorId)
                .query(Long.class)
                .single();
    }

    public long countOwnTasks(long initiatorId) {
        return jdbc.sql("select count(*) from task where initiator_id = :initiatorId")
                .param("initiatorId", initiatorId)
                .query(Long.class)
                .single();
    }

    public List<TaskRow> listAllTasks(int limit, long offset) {
        return jdbc.sql("select " + TASK_COLUMNS + TASK_FROM
                        + " order by t.created_at desc, t.task_id desc limit :limit offset :offset")
                .param("limit", limit)
                .param("offset", offset)
                .query(TASK_ROW)
                .list();
    }

    public long countAllTasks() {
        return jdbc.sql("select count(*) from task").query(Long.class).single();
    }

    public List<AuditEventRow> listAudit(UUID taskId) {
        return jdbc.sql("""
                select e.event_id, e.task_id, e.event_type, e.actor_user_id, u.username as actor_username,
                       e.actor_role, e.occurred_at, e.details::text as details
                from task_audit_event e left join demo_user u on u.id = e.actor_user_id
                where e.task_id = :taskId
                order by e.event_id
                """)
                .param("taskId", taskId)
                .query((rs, n) -> new AuditEventRow(
                        rs.getLong("event_id"),
                        rs.getObject("task_id", UUID.class),
                        AuditEventType.valueOf(rs.getString("event_type")),
                        rs.getObject("actor_user_id", Long.class),
                        rs.getString("actor_username"),
                        rs.getString("actor_role"),
                        instant(rs, "occurred_at"),
                        rs.getString("details")))
                .list();
    }

    public Optional<OutboxRow> findOutbox(UUID taskId) {
        return jdbc.sql("""
                select outbox_id, message_type, schema_version, status, available_at, created_at, updated_at,
                       attempt_count, locked_until, last_error_code, last_error_detail, acknowledged_at
                from task_outbox where task_id = :taskId
                """)
                .param("taskId", taskId)
                .query((rs, n) -> new OutboxRow(
                        rs.getLong("outbox_id"),
                        rs.getString("message_type"),
                        rs.getInt("schema_version"),
                        OutboxStatus.valueOf(rs.getString("status")),
                        instant(rs, "available_at"),
                        instant(rs, "created_at"),
                        instant(rs, "updated_at"),
                        rs.getInt("attempt_count"),
                        nullableInstant(rs, "locked_until"),
                        rs.getString("last_error_code"),
                        rs.getString("last_error_detail"),
                        nullableInstant(rs, "acknowledged_at")))
                .optional();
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
