package com.reliabletaskexchange.backend.result;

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

/** JDBC-доступ к inbox результатов, логическим сообщениям и проекции результата задания. */
@Repository
public class ResultInboxRepository {

    /** Сырой вызов: сохранённые байты (тело или префикс), фактически прочитанный объём и отпечаток. */
    public record RawReceipt(byte[] storedPayload, int observedBytes, boolean truncated, Long declaredLength,
            String contentType, String sha256) {
    }

    public record TaskKey(UUID taskId, UUID businessKey) {
    }

    public record MessageRow(UUID messageId, UUID taskId, UUID businessKey, String fingerprint, String resultStatus,
            Instant externalCreatedAt, String details, long createdByArrivalSeq, Instant acceptedAt) {
    }

    public record StateRow(UUID taskId, UUID currentMessageId, long currentArrivalSeq, String currentResultStatus,
            UUID confirmedMessageId, Long confirmedArrivalSeq, Instant confirmedAt, Instant firstAcceptedAt,
            Instant updatedAt, long version) {
    }

    /** Безопасное представление вызова: без сырого тела. */
    public record ReceiptRow(long arrivalSeq, Instant receivedAt, String outcome, int httpStatus, String errorField,
            int observedBytes, boolean bodyTruncated, Long declaredLength, String bodySha256, UUID messageId,
            UUID businessKey, UUID taskId, String resultStatus, Instant externalCreatedAt) {
    }

    private static final String RECEIPT_COLUMNS = """
            arrival_seq, received_at, outcome, http_status, error_field, observed_bytes, body_truncated,
            declared_length, body_sha256, message_id, business_key, task_id, result_status, external_created_at
            """;

    private final JdbcClient jdbc;

    public ResultInboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long nextArrivalSeq() {
        return jdbc.sql("select nextval('task_result_arrival_seq')").query(Long.class).single();
    }

    /** Сериализует все вызовы с одним messageId (в том числе для разных заданий) до конца транзакции. */
    public void lockMessageId(UUID messageId) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(cast(:id as text), 5))")
                .param("id", messageId.toString())
                .query((rs, n) -> 1)
                .list();
    }

    public Optional<TaskKey> findTaskByBusinessKey(UUID businessKey) {
        return jdbc.sql("select task_id, business_key from task where business_key = :bk")
                .param("bk", businessKey)
                .query((rs, n) -> new TaskKey(rs.getObject("task_id", UUID.class),
                        rs.getObject("business_key", UUID.class)))
                .optional();
    }

    /** Блокировка строки задания: сериализует результат, доставку и действия оператора по заданию. */
    public void lockTask(UUID taskId) {
        jdbc.sql("select task_id from task where task_id = :id for no key update")
                .param("id", taskId)
                .query((rs, n) -> 1)
                .list();
    }

    public void insertReceipt(long arrivalSeq, Instant receivedAt, RawReceipt raw, ResultOutcome outcome,
            String errorField, IncomingResult.Valid valid, UUID taskId) {
        jdbc.sql("""
                insert into task_result_receipt
                    (arrival_seq, received_at, content_type, declared_length, observed_bytes, body_truncated,
                     body_sha256, raw_payload, outcome, http_status, error_field, schema_version, message_id,
                     business_key, task_id, result_status, external_created_at, details)
                values (:seq, :receivedAt, :contentType, :declared, :observed, :truncated, :sha, :payload, :outcome,
                        :status, :field, :schemaVersion, :messageId, :businessKey, :taskId, :resultStatus,
                        :createdAt, :details)
                """)
                .param("seq", arrivalSeq)
                .param("receivedAt", odt(receivedAt))
                .param("contentType", raw.contentType(), Types.VARCHAR)
                .param("declared", raw.declaredLength(), Types.BIGINT)
                .param("observed", raw.observedBytes())
                .param("truncated", raw.truncated())
                .param("sha", raw.sha256())
                .param("payload", raw.storedPayload())
                .param("outcome", outcome.name())
                .param("status", outcome.httpStatus())
                .param("field", errorField, Types.VARCHAR)
                .param("schemaVersion", valid == null ? null : valid.schemaVersion(), Types.INTEGER)
                .param("messageId", valid == null ? null : valid.messageId(), Types.OTHER)
                .param("businessKey", valid == null ? null : valid.businessKey(), Types.OTHER)
                .param("taskId", taskId, Types.OTHER)
                .param("resultStatus", valid == null ? null : valid.resultStatus(), Types.VARCHAR)
                .param("createdAt", valid == null ? null : odt(valid.externalCreatedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("details", valid == null ? null : valid.details(), Types.VARCHAR)
                .update();
    }

    public Optional<MessageRow> findMessage(UUID messageId) {
        return jdbc.sql("""
                select message_id, task_id, business_key, fingerprint, result_status, external_created_at, details,
                       created_by_arrival_seq, accepted_at
                from task_result_message where message_id = :id
                """)
                .param("id", messageId)
                .query(ResultInboxRepository::message)
                .optional();
    }

    public void insertMessage(IncomingResult.Valid valid, UUID taskId, long arrivalSeq, Instant now) {
        jdbc.sql("""
                insert into task_result_message
                    (message_id, task_id, business_key, fingerprint, result_status, external_created_at, details,
                     created_by_arrival_seq, accepted_at)
                values (:id, :taskId, :bk, :fp, :status, :createdAt, :details, :seq, :now)
                """)
                .param("id", valid.messageId())
                .param("taskId", taskId)
                .param("bk", valid.businessKey())
                .param("fp", valid.fingerprint())
                .param("status", valid.resultStatus())
                .param("createdAt", odt(valid.externalCreatedAt()))
                .param("details", valid.details())
                .param("seq", arrivalSeq)
                .param("now", odt(now))
                .update();
    }

    public Optional<StateRow> findState(UUID taskId) {
        return jdbc.sql("""
                select task_id, current_message_id, current_arrival_seq, current_result_status, confirmed_message_id,
                       confirmed_arrival_seq, confirmed_at, first_accepted_at, updated_at, version
                from task_result_state where task_id = :id
                """)
                .param("id", taskId)
                .query((rs, n) -> new StateRow(rs.getObject("task_id", UUID.class),
                        rs.getObject("current_message_id", UUID.class), rs.getLong("current_arrival_seq"),
                        rs.getString("current_result_status"), rs.getObject("confirmed_message_id", UUID.class),
                        rs.getObject("confirmed_arrival_seq", Long.class), nullable(rs, "confirmed_at"),
                        instant(rs, "first_accepted_at"), instant(rs, "updated_at"), rs.getLong("version")))
                .optional();
    }

    public void insertState(UUID taskId, IncomingResult.Valid valid, long arrivalSeq, boolean confirm, Instant now) {
        jdbc.sql("""
                insert into task_result_state
                    (task_id, current_message_id, current_arrival_seq, current_result_status, confirmed_message_id,
                     confirmed_arrival_seq, confirmed_at, first_accepted_at, updated_at)
                values (:taskId, :id, :seq, :status, :confirmedId, :confirmedSeq, :confirmedAt, :now, :now)
                """)
                .param("taskId", taskId)
                .param("id", valid.messageId())
                .param("seq", arrivalSeq)
                .param("status", valid.resultStatus())
                .param("confirmedId", confirm ? valid.messageId() : null, Types.OTHER)
                .param("confirmedSeq", confirm ? arrivalSeq : null, Types.BIGINT)
                .param("confirmedAt", confirm ? odt(now) : null, Types.TIMESTAMP_WITH_TIMEZONE)
                .param("now", odt(now))
                .update();
    }

    /**
     * CAS-обновление проекции: текущее сообщение меняется только на более поздний arrival_seq, подтверждение
     * устанавливается только один раз. {@code false} — версия устарела.
     */
    public boolean updateState(StateRow state, IncomingResult.Valid valid, long arrivalSeq, boolean becomeCurrent,
            boolean confirm, Instant now) {
        return jdbc.sql("""
                update task_result_state
                set current_message_id = case when :current then cast(:id as uuid) else current_message_id end,
                    current_arrival_seq = case when :current then :seq else current_arrival_seq end,
                    current_result_status = case when :current then :status else current_result_status end,
                    confirmed_message_id = case when :confirm then cast(:id as uuid) else confirmed_message_id end,
                    confirmed_arrival_seq = case when :confirm then :seq else confirmed_arrival_seq end,
                    confirmed_at = case when :confirm then :now else confirmed_at end,
                    updated_at = :now, version = version + 1
                where task_id = :taskId and version = :version
                  and (not :current or current_arrival_seq < :seq)
                  and (not :confirm or confirmed_message_id is null)
                """)
                .param("current", becomeCurrent)
                .param("confirm", confirm)
                .param("id", valid.messageId().toString())
                .param("seq", arrivalSeq)
                .param("status", valid.resultStatus())
                .param("now", odt(now))
                .param("taskId", state.taskId())
                .param("version", state.version())
                .update() == 1;
    }

    public List<ReceiptRow> listReceiptsForTask(UUID taskId, int limit) {
        return jdbc.sql("select " + RECEIPT_COLUMNS + " from task_result_receipt where task_id = :id"
                        + " order by arrival_seq desc limit :limit")
                .param("id", taskId)
                .param("limit", limit)
                .query(ResultInboxRepository::receipt)
                .list();
    }

    public List<ReceiptRow> listReceipts(int limit, long offset) {
        return jdbc.sql("select " + RECEIPT_COLUMNS + " from task_result_receipt"
                        + " order by arrival_seq desc limit :limit offset :offset")
                .param("limit", limit)
                .param("offset", offset)
                .query(ResultInboxRepository::receipt)
                .list();
    }

    public long countReceipts() {
        return jdbc.sql("select count(*) from task_result_receipt").query(Long.class).single();
    }

    public Optional<ReceiptRow> latestReceiptForTask(UUID taskId) {
        return listReceiptsForTask(taskId, 1).stream().findFirst();
    }

    /**
     * Самое раннее получение логического сообщения: наименьший arrival_seq среди его валидных вхождений
     * (ACCEPTED/DUPLICATE). Не зависит от того, какая транзакция создала строку сообщения.
     */
    public Map<UUID, Long> earliestArrivals(UUID taskId) {
        Map<UUID, Long> out = new java.util.HashMap<>();
        jdbc.sql("""
                select message_id, min(arrival_seq) as earliest from task_result_receipt
                where task_id = :id and outcome in ('ACCEPTED', 'DUPLICATE') group by message_id
                """)
                .param("id", taskId)
                .query((rs, n) -> out.put(rs.getObject("message_id", UUID.class), rs.getLong("earliest")))
                .list();
        return out;
    }

    public List<MessageRow> listMessages(UUID taskId) {
        return jdbc.sql("""
                select message_id, task_id, business_key, fingerprint, result_status, external_created_at, details,
                       created_by_arrival_seq, accepted_at
                from task_result_message where task_id = :id order by created_by_arrival_seq limit 1000
                """)
                .param("id", taskId)
                .query(ResultInboxRepository::message)
                .list();
    }

    private static MessageRow message(ResultSet rs, int n) throws SQLException {
        return new MessageRow(rs.getObject("message_id", UUID.class), rs.getObject("task_id", UUID.class),
                rs.getObject("business_key", UUID.class), rs.getString("fingerprint"), rs.getString("result_status"),
                instant(rs, "external_created_at"), rs.getString("details"), rs.getLong("created_by_arrival_seq"),
                instant(rs, "accepted_at"));
    }

    private static ReceiptRow receipt(ResultSet rs, int n) throws SQLException {
        return new ReceiptRow(rs.getLong("arrival_seq"), instant(rs, "received_at"), rs.getString("outcome"),
                rs.getInt("http_status"), rs.getString("error_field"), rs.getInt("observed_bytes"),
                rs.getBoolean("body_truncated"), rs.getObject("declared_length", Long.class),
                rs.getString("body_sha256"), rs.getObject("message_id", UUID.class),
                rs.getObject("business_key", UUID.class), rs.getObject("task_id", UUID.class),
                rs.getString("result_status"), nullable(rs, "external_created_at"));
    }

    static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    static Instant nullable(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
