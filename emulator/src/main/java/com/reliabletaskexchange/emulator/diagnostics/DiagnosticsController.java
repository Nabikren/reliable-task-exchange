package com.reliabletaskexchange.emulator.diagnostics;

import com.reliabletaskexchange.emulator.web.EmulatorApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only диагностика эмулятора — независимый от backend источник истины. Число исполнений берётся из
 * {@code ext_execution} (unique по businessKey), а не из числа HTTP-запросов. Пагинация ограничена 1..100,
 * сортировка детерминирована. Локальный демонстрационный стенд, без аутентификации.
 */
@RestController
@RequestMapping("/api/diagnostics")
@Transactional(readOnly = true)
public class DiagnosticsController {

    static final int MAX_SIZE = 100;

    public record OperationView(UUID businessKey, UUID taskId, String state, Instant acceptedAt, Instant executedAt,
            int executionCount, int attemptCount, String resultMode) {
    }

    public record AttemptView(long acceptSeq, UUID attemptId, String responseDisposition, Instant receivedAt) {
    }

    public record SendAttemptView(int attemptNumber, String outcome, Instant startedAt, Instant finishedAt,
            Integer httpStatus, String errorCode) {
    }

    public record DispatchView(long dispatchId, int dispatchSeq, UUID messageId, String state, Instant dueAt,
            int attemptCount, String lastErrorCode, Instant deliveredAt, Instant parkedAt,
            List<SendAttemptView> sendAttempts) {
    }

    public record MessageView(UUID messageId, int messageSeq, String resultStatus, Instant externalCreatedAt,
            String details, boolean malformed) {
    }

    public record OperationDetail(OperationView operation, List<AttemptView> attempts, List<MessageView> messages,
            List<DispatchView> dispatches) {
    }

    public record ExecutionCountView(UUID businessKey, UUID taskId, String state, int executionCount,
            int attemptCount) {
    }

    public record Summary(long operations, long acceptedNotExecuted, long executions, int maxExecutionsPerBusinessKey,
            long attempts, long ingressEvents, long resultMessages, long pendingDispatches, long deliveredDispatches,
            long parkedDispatches) {
    }

    public record IngressView(long eventId, Instant receivedAt, String outcome, int httpStatus, String faultMode,
            UUID attemptId, UUID businessKey, UUID taskId, String detail) {
    }

    public record Page<T>(List<T> items, int page, int size, long totalItems) {
    }

    private static final String OPERATION_SELECT = """
            select o.business_key, o.task_id, o.state, o.accepted_at, o.executed_at, o.result_mode,
                   (select count(*) from ext_execution e where e.business_key = o.business_key) as execution_count,
                   (select count(*) from ext_delivery_attempt a where a.business_key = o.business_key) as attempt_count
            from ext_operation o
            """;

    private final JdbcClient jdbc;

    public DiagnosticsController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/operations")
    public Page<OperationView> operations(@RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            @RequestParam(name = "taskId", required = false) UUID taskId) {
        validatePage(page, size);
        String where = taskId == null ? "" : " where o.task_id = :taskId";
        var query = jdbc.sql(OPERATION_SELECT + where
                        + " order by o.accepted_at desc, o.business_key desc limit :limit offset :offset")
                .param("limit", size)
                .param("offset", (long) page * size);
        var count = jdbc.sql("select count(*) from ext_operation o" + where);
        if (taskId != null) {
            query = query.param("taskId", taskId);
            count = count.param("taskId", taskId);
        }
        return new Page<>(query.query(DiagnosticsController::operation).list(), page, size,
                count.query(Long.class).single());
    }

    @GetMapping("/operations/{businessKey}")
    public OperationDetail operation(@PathVariable("businessKey") UUID businessKey) {
        OperationView operation = findOperation(businessKey);
        List<AttemptView> attempts = jdbc.sql("""
                select accept_seq, attempt_id, response_disposition, received_at from ext_delivery_attempt
                where business_key = :bk order by accept_seq limit 1000
                """)
                .param("bk", businessKey)
                .query((rs, n) -> new AttemptView(rs.getLong("accept_seq"), rs.getObject("attempt_id", UUID.class),
                        rs.getString("response_disposition"), instant(rs, "received_at")))
                .list();
        List<MessageView> messages = jdbc.sql("""
                select message_id, message_seq, result_status, external_created_at, details, malformed
                from ext_result_message where business_key = :bk order by message_seq
                """)
                .param("bk", businessKey)
                .query((rs, n) -> new MessageView(rs.getObject("message_id", UUID.class), rs.getInt("message_seq"),
                        rs.getString("result_status"), instant(rs, "external_created_at"), rs.getString("details"),
                        rs.getBoolean("malformed")))
                .list();
        List<DispatchView> dispatches = jdbc.sql("""
                select dispatch_id, dispatch_seq, message_id, state, due_at, attempt_count, last_error_code,
                       delivered_at, parked_at
                from ext_result_dispatch where business_key = :bk order by dispatch_seq
                """)
                .param("bk", businessKey)
                .query((rs, n) -> new DispatchView(rs.getLong("dispatch_id"), rs.getInt("dispatch_seq"),
                        rs.getObject("message_id", UUID.class), rs.getString("state"), instant(rs, "due_at"),
                        rs.getInt("attempt_count"), rs.getString("last_error_code"), nullable(rs, "delivered_at"),
                        nullable(rs, "parked_at"), sendAttempts(rs.getLong("dispatch_id"))))
                .list();
        return new OperationDetail(operation, attempts, messages, dispatches);
    }

    /** Однозначная проверка однократного исполнения для операции (по businessKey). */
    @GetMapping("/operations/{businessKey}/execution-count")
    public ExecutionCountView executionCount(@PathVariable("businessKey") UUID businessKey) {
        OperationView o = findOperation(businessKey);
        return new ExecutionCountView(o.businessKey(), o.taskId(), o.state(), o.executionCount(), o.attemptCount());
    }

    /** То же по taskId (удобно для проверки по данным backend). */
    @GetMapping("/execution-count")
    public ExecutionCountView executionCountByTask(@RequestParam("taskId") UUID taskId) {
        OperationView o = jdbc.sql(OPERATION_SELECT + " where o.task_id = :taskId order by o.accepted_at limit 1")
                .param("taskId", taskId)
                .query(DiagnosticsController::operation)
                .optional()
                .orElseThrow(DiagnosticsController::notFound);
        return new ExecutionCountView(o.businessKey(), o.taskId(), o.state(), o.executionCount(), o.attemptCount());
    }

    @GetMapping("/summary")
    public Summary summary() {
        return jdbc.sql("""
                select (select count(*) from ext_operation) as operations,
                       (select count(*) from ext_operation where state = 'ACCEPTED') as accepted_not_executed,
                       (select count(*) from ext_execution) as executions,
                       (select coalesce(max(c), 0) from (select count(*) as c from ext_execution
                                                         group by business_key) x) as max_per_key,
                       (select count(*) from ext_delivery_attempt) as attempts,
                       (select count(*) from ext_ingress_event) as ingress,
                       (select count(*) from ext_result_message) as messages,
                       (select count(*) from ext_result_dispatch where state in ('PENDING', 'IN_PROGRESS')) as pending,
                       (select count(*) from ext_result_dispatch where state = 'DELIVERED') as delivered,
                       (select count(*) from ext_result_dispatch where state = 'PARKED') as parked
                """)
                .query((rs, n) -> new Summary(rs.getLong("operations"), rs.getLong("accepted_not_executed"),
                        rs.getLong("executions"), rs.getInt("max_per_key"), rs.getLong("attempts"),
                        rs.getLong("ingress"), rs.getLong("messages"), rs.getLong("pending"),
                        rs.getLong("delivered"), rs.getLong("parked")))
                .single();
    }

    @GetMapping("/ingress")
    public Page<IngressView> ingress(@RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            @RequestParam(name = "businessKey", required = false) UUID businessKey) {
        validatePage(page, size);
        String where = businessKey == null ? "" : " where business_key = :bk";
        var query = jdbc.sql("""
                select event_id, received_at, outcome, http_status, fault_mode, attempt_id, business_key, task_id,
                       detail from ext_ingress_event""" + where + " order by event_id desc limit :limit offset :offset")
                .param("limit", size)
                .param("offset", (long) page * size);
        var count = jdbc.sql("select count(*) from ext_ingress_event" + where);
        if (businessKey != null) {
            query = query.param("bk", businessKey);
            count = count.param("bk", businessKey);
        }
        List<IngressView> items = query.query((rs, n) -> new IngressView(rs.getLong("event_id"),
                instant(rs, "received_at"), rs.getString("outcome"), rs.getInt("http_status"),
                rs.getString("fault_mode"), rs.getObject("attempt_id", UUID.class),
                rs.getObject("business_key", UUID.class), rs.getObject("task_id", UUID.class),
                rs.getString("detail"))).list();
        return new Page<>(items, page, size, count.query(Long.class).single());
    }

    private List<SendAttemptView> sendAttempts(long dispatchId) {
        return jdbc.sql("""
                select attempt_number, outcome, started_at, finished_at, http_status, error_code
                from ext_result_send_attempt where dispatch_id = :id order by attempt_number limit 100
                """)
                .param("id", dispatchId)
                .query((rs, n) -> new SendAttemptView(rs.getInt("attempt_number"), rs.getString("outcome"),
                        instant(rs, "started_at"), nullable(rs, "finished_at"),
                        rs.getObject("http_status", Integer.class), rs.getString("error_code")))
                .list();
    }

    private OperationView findOperation(UUID businessKey) {
        return jdbc.sql(OPERATION_SELECT + " where o.business_key = :bk")
                .param("bk", businessKey)
                .query(DiagnosticsController::operation)
                .optional()
                .orElseThrow(DiagnosticsController::notFound);
    }

    private static OperationView operation(ResultSet rs, int n) throws SQLException {
        return new OperationView(rs.getObject("business_key", UUID.class), rs.getObject("task_id", UUID.class),
                rs.getString("state"), instant(rs, "accepted_at"), nullable(rs, "executed_at"),
                rs.getInt("execution_count"), rs.getInt("attempt_count"), rs.getString("result_mode"));
    }

    private static void validatePage(int page, int size) {
        if (page < 0 || page > 1_000_000 || size < 1 || size > MAX_SIZE) {
            throw new EmulatorApiException(HttpStatus.BAD_REQUEST, "INVALID_PAGE",
                    "page must be >= 0 and size in 1.." + MAX_SIZE);
        }
    }

    private static EmulatorApiException notFound() {
        return new EmulatorApiException(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND", "Operation not found");
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static Instant nullable(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
