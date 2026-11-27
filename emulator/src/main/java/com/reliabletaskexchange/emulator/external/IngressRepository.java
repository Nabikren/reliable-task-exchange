package com.reliabletaskexchange.emulator.external;

import com.reliabletaskexchange.emulator.faults.ResultMode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** JDBC-доступ к операциям, принятым попыткам и журналу входящих запросов. */
@Repository
public class IngressRepository {

    public record ExistingOperation(UUID taskId, String fingerprint) {
    }

    public record ExistingAttempt(UUID businessKey, String fingerprint) {
    }

    private final JdbcClient jdbc;

    public IngressRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<ExistingOperation> findOperation(UUID businessKey) {
        return jdbc.sql("select task_id, payload_fingerprint from ext_operation where business_key = :bk")
                .param("bk", businessKey)
                .query((rs, n) -> new ExistingOperation(rs.getObject("task_id", UUID.class),
                        rs.getString("payload_fingerprint")))
                .optional();
    }

    /** {@code false}, если операция с таким businessKey уже существует (или её только что создал конкурент). */
    public boolean insertOperation(IncomingTask task, String fingerprint, ResultMode resultMode, long resultDelayMs,
            Instant now) {
        return jdbc.sql("""
                insert into ext_operation (business_key, task_id, schema_version, title, description,
                                           payload_fingerprint, state, result_mode, result_delay_ms, accepted_at,
                                           updated_at)
                values (:bk, :taskId, :schemaVersion, :title, :description, :fp, 'ACCEPTED', :resultMode, :delay,
                        :now, :now)
                on conflict (business_key) do nothing
                """)
                .param("bk", task.businessKey())
                .param("taskId", task.taskId())
                .param("schemaVersion", task.schemaVersion())
                .param("title", task.title())
                .param("description", task.description())
                .param("fp", fingerprint)
                .param("resultMode", resultMode.name())
                .param("delay", resultDelayMs)
                .param("now", odt(now))
                .update() == 1;
    }

    /** {@code false}, если attemptId уже принят (повтор того же HTTP-запроса или конфликт). */
    public boolean insertAttempt(IncomingTask task, String fingerprint, boolean responseLost, Instant now) {
        return jdbc.sql("""
                insert into ext_delivery_attempt (attempt_id, business_key, task_id, payload_fingerprint,
                                                  response_disposition, received_at)
                values (:attemptId, :bk, :taskId, :fp, :disposition, :now)
                on conflict (attempt_id) do nothing
                """)
                .param("attemptId", task.attemptId())
                .param("bk", task.businessKey())
                .param("taskId", task.taskId())
                .param("fp", fingerprint)
                .param("disposition", responseLost ? "RESPONSE_LOST" : "ACK_SENT")
                .param("now", odt(now))
                .update() == 1;
    }

    public Optional<ExistingAttempt> findAttempt(UUID attemptId) {
        return jdbc.sql("select business_key, payload_fingerprint from ext_delivery_attempt where attempt_id = :id")
                .param("id", attemptId)
                .query((rs, n) -> new ExistingAttempt(rs.getObject("business_key", UUID.class),
                        rs.getString("payload_fingerprint")))
                .optional();
    }

    public void insertEvent(IngressOutcome outcome, int httpStatus, String faultMode, UUID attemptId,
            UUID businessKey, UUID taskId, String detail, Instant now) {
        jdbc.sql("""
                insert into ext_ingress_event (received_at, outcome, http_status, fault_mode, attempt_id,
                                               business_key, task_id, detail)
                values (:now, :outcome, :status, :fault, :attemptId, :bk, :taskId, :detail)
                """)
                .param("now", odt(now))
                .param("outcome", outcome.name())
                .param("status", httpStatus)
                .param("fault", faultMode, java.sql.Types.VARCHAR)
                .param("attemptId", attemptId, java.sql.Types.OTHER)
                .param("bk", businessKey, java.sql.Types.OTHER)
                .param("taskId", taskId, java.sql.Types.OTHER)
                .param("detail", detail == null || detail.length() <= 300 ? detail : detail.substring(0, 300),
                        java.sql.Types.VARCHAR)
                .update();
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
