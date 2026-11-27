package com.reliabletaskexchange.backend.reconciliation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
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

/** Неизменяемые снимки сверки. */
@Repository
public class ReconciliationRepository {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record RunRow(UUID runId, UUID taskId, UUID businessKey, long operatorId, String operatorUsername,
            Instant startedAt, Instant finishedAt, String status, String errorCode, Integer externalHttpStatus,
            String localSnapshotJson, String externalSnapshotJson, String discrepanciesJson) {
    }

    private static final String COLUMNS = """
            r.run_id, r.task_id, r.business_key, r.operator_id, u.username, r.started_at, r.finished_at, r.status,
            r.error_code, r.external_http_status, r.local_snapshot::text as local_snapshot,
            r.external_snapshot::text as external_snapshot, r.discrepancies::text as discrepancies
            """;

    private final JdbcClient jdbc;

    public ReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID runId, UUID taskId, UUID businessKey, long operatorId, Instant startedAt,
            Instant finishedAt, String status, String errorCode, Integer httpStatus, Map<String, Object> local,
            Map<String, Object> external, List<Map<String, Object>> discrepancies) {
        jdbc.sql("""
                insert into task_reconciliation_run
                    (run_id, task_id, business_key, operator_id, started_at, finished_at, status, error_code,
                     external_http_status, local_snapshot, external_snapshot, discrepancies)
                values (:runId, :taskId, :bk, :operatorId, :started, :finished, :status, :error, :http,
                        cast(:local as jsonb), cast(:external as jsonb), cast(:discrepancies as jsonb))
                """)
                .param("runId", runId)
                .param("taskId", taskId)
                .param("bk", businessKey)
                .param("operatorId", operatorId)
                .param("started", odt(startedAt))
                .param("finished", odt(finishedAt))
                .param("status", status)
                .param("error", errorCode, Types.VARCHAR)
                .param("http", httpStatus, Types.INTEGER)
                .param("local", JSON.writeValueAsString(local))
                .param("external", external == null ? null : JSON.writeValueAsString(external), Types.VARCHAR)
                .param("discrepancies", JSON.writeValueAsString(discrepancies))
                .update();
    }

    public Optional<RunRow> find(UUID runId) {
        return jdbc.sql("select " + COLUMNS + " from task_reconciliation_run r join demo_user u on u.id = r.operator_id"
                        + " where r.run_id = :id")
                .param("id", runId)
                .query(ReconciliationRepository::row)
                .optional();
    }

    public List<RunRow> listForTask(UUID taskId, int limit) {
        return jdbc.sql("select " + COLUMNS + " from task_reconciliation_run r join demo_user u on u.id = r.operator_id"
                        + " where r.task_id = :id order by r.started_at desc, r.run_id desc limit :limit")
                .param("id", taskId)
                .param("limit", limit)
                .query(ReconciliationRepository::row)
                .list();
    }

    private static RunRow row(ResultSet rs, int n) throws SQLException {
        return new RunRow(rs.getObject("run_id", UUID.class), rs.getObject("task_id", UUID.class),
                rs.getObject("business_key", UUID.class), rs.getLong("operator_id"), rs.getString("username"),
                rs.getObject("started_at", OffsetDateTime.class).toInstant(),
                rs.getObject("finished_at", OffsetDateTime.class).toInstant(), rs.getString("status"),
                rs.getString("error_code"), rs.getObject("external_http_status", Integer.class),
                rs.getString("local_snapshot"), rs.getString("external_snapshot"), rs.getString("discrepancies"));
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
