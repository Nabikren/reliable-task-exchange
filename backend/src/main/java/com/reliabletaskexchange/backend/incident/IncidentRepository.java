package com.reliabletaskexchange.backend.incident;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** JDBC-доступ к операционным инцидентам и операторским действиям закрытия. */
@Repository
public class IncidentRepository {

    public record IncidentRow(long incidentId, UUID taskId, int generation, String state, String openReason,
            Instant openedAt, Instant closedAt, Long closedBy, String closedByUsername, String closeReason,
            String closeCode) {
    }

    /** Строка очереди внимания оператора. */
    public record QueueRow(long incidentId, UUID taskId, UUID businessKey, String title, int generation,
            String openReason, Instant openedAt, String deliveryStatus) {
    }

    public record ResolutionAction(UUID taskId, String actionType, int fingerprintVersion, String fingerprint,
            String previousStatus, Instant resolvedAt, Long incidentId) {
    }

    private static final String INCIDENT_COLUMNS = """
            i.incident_id, i.task_id, i.generation, i.state, i.open_reason, i.opened_at, i.closed_at, i.closed_by,
            u.username as closed_by_username, i.close_reason, i.close_code
            """;

    private final JdbcClient jdbc;

    public IncidentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<IncidentRow> findOpenForUpdate(UUID taskId) {
        return jdbc.sql("select " + INCIDENT_COLUMNS + " from task_incident i left join demo_user u on u.id = i.closed_by"
                        + " where i.task_id = :id and i.state = 'OPEN' for update of i")
                .param("id", taskId)
                .query(IncidentRepository::incident)
                .optional();
    }

    public Optional<IncidentRow> findLatest(UUID taskId) {
        return jdbc.sql("select " + INCIDENT_COLUMNS + " from task_incident i left join demo_user u on u.id = i.closed_by"
                        + " where i.task_id = :id order by i.generation desc limit 1")
                .param("id", taskId)
                .query(IncidentRepository::incident)
                .optional();
    }

    public Optional<IncidentRow> findById(long incidentId) {
        return jdbc.sql("select " + INCIDENT_COLUMNS + " from task_incident i left join demo_user u on u.id = i.closed_by"
                        + " where i.incident_id = :id")
                .param("id", incidentId)
                .query(IncidentRepository::incident)
                .optional();
    }

    public List<IncidentRow> listForTask(UUID taskId) {
        return jdbc.sql("select " + INCIDENT_COLUMNS + " from task_incident i left join demo_user u on u.id = i.closed_by"
                        + " where i.task_id = :id order by i.generation limit 100")
                .param("id", taskId)
                .query(IncidentRepository::incident)
                .list();
    }

    public int maxGeneration(UUID taskId) {
        return jdbc.sql("select coalesce(max(generation), 0) from task_incident where task_id = :id")
                .param("id", taskId)
                .query(Integer.class)
                .single();
    }

    public long insertOpen(UUID taskId, int generation, String reason, Instant now) {
        return jdbc.sql("""
                insert into task_incident (task_id, generation, state, open_reason, opened_at)
                values (:id, :generation, 'OPEN', :reason, :now)
                returning incident_id
                """)
                .param("id", taskId)
                .param("generation", generation)
                .param("reason", reason)
                .param("now", odt(now))
                .query(Long.class)
                .single();
    }

    /** Однократное закрытие открытого инцидента (CAS по состоянию OPEN). */
    public boolean close(long incidentId, String state, Long closedBy, String reason, String code, Instant now) {
        return jdbc.sql("""
                update task_incident set state = :state, closed_at = :now, closed_by = :closedBy,
                       close_reason = :reason, close_code = :code
                where incident_id = :id and state = 'OPEN'
                """)
                .param("state", state)
                .param("now", odt(now))
                .param("closedBy", closedBy, Types.BIGINT)
                .param("reason", reason, Types.VARCHAR)
                .param("code", code)
                .param("id", incidentId)
                .update() == 1;
    }

    public List<QueueRow> listOpen(int limit, long offset) {
        return jdbc.sql("""
                select i.incident_id, i.task_id, t.business_key, t.title, i.generation, i.open_reason, i.opened_at,
                       t.status
                from task_incident i join task t on t.task_id = i.task_id
                where i.state = 'OPEN'
                order by i.opened_at, i.incident_id
                limit :limit offset :offset
                """)
                .param("limit", limit)
                .param("offset", offset)
                .query((rs, n) -> new QueueRow(rs.getLong("incident_id"), rs.getObject("task_id", UUID.class),
                        rs.getObject("business_key", UUID.class), rs.getString("title"), rs.getInt("generation"),
                        rs.getString("open_reason"), instant(rs, "opened_at"), rs.getString("status")))
                .list();
    }

    public long countOpen() {
        return jdbc.sql("select count(*) from task_incident where state = 'OPEN'").query(Long.class).single();
    }

    public Optional<ResolutionAction> findAction(long operatorId, String key) {
        return jdbc.sql("""
                select task_id, action_type, fingerprint_version, request_fingerprint, previous_status, scheduled_at,
                       incident_id
                from task_operator_action where operator_id = :operatorId and idempotency_key = :key
                """)
                .param("operatorId", operatorId)
                .param("key", key)
                .query((rs, n) -> new ResolutionAction(rs.getObject("task_id", UUID.class),
                        rs.getString("action_type"), rs.getInt("fingerprint_version"),
                        rs.getString("request_fingerprint"), rs.getString("previous_status"),
                        instant(rs, "scheduled_at"), rs.getObject("incident_id", Long.class)))
                .optional();
    }

    public boolean insertResolutionAction(long operatorId, String key, UUID taskId, String fingerprint, String reason,
            String previousDeliveryStatus, long incidentId, Instant now) {
        return jdbc.sql("""
                insert into task_operator_action
                    (operator_id, idempotency_key, action_type, task_id, fingerprint_version, request_fingerprint,
                     reason, previous_status, scheduled_at, created_at, incident_id)
                values (:operatorId, :key, 'RESOLVE_WITHOUT_RESULT', :taskId, 1, :fingerprint, :reason,
                        :previousStatus, :now, :now, :incidentId)
                on conflict (operator_id, idempotency_key) do nothing
                """)
                .param("operatorId", operatorId)
                .param("key", key)
                .param("taskId", taskId)
                .param("fingerprint", fingerprint)
                .param("reason", reason)
                .param("previousStatus", previousDeliveryStatus)
                .param("now", odt(now))
                .param("incidentId", incidentId)
                .update() == 1;
    }

    private static IncidentRow incident(ResultSet rs, int n) throws SQLException {
        return new IncidentRow(rs.getLong("incident_id"), rs.getObject("task_id", UUID.class), rs.getInt("generation"),
                rs.getString("state"), rs.getString("open_reason"), instant(rs, "opened_at"),
                nullable(rs, "closed_at"), rs.getObject("closed_by", Long.class), rs.getString("closed_by_username"),
                rs.getString("close_reason"), rs.getString("close_code"));
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static Instant nullable(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
