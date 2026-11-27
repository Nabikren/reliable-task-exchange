package com.reliabletaskexchange.emulator.execution;

import com.reliabletaskexchange.emulator.faults.ResultMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Фактическое исполнение принятой операции — отдельная транзакция, отдельная от приёма:
 * блокировка строки операции ({@code for update [skip locked]}), запись {@code ext_execution},
 * {@code ACCEPTED -> EXECUTED} и result outbox — атомарно. Сетевых вызовов нет.
 *
 * <p>Однократность обеспечивают два независимых механизма PostgreSQL: блокировка строки с повторной проверкой
 * состояния и {@code unique(business_key)} в {@code ext_execution}. Падение процесса до commit откатывает всё —
 * операция остаётся ACCEPTED и будет исполнена позже; блокировки строк снимаются вместе с соединением, поэтому
 * отдельная lease не требуется и операция не зависает навечно.
 */
@Service
public class ExecutionService {

    private static final Logger log = LoggerFactory.getLogger(ExecutionService.class);

    record Candidate(UUID businessKey, String title, ResultMode resultMode, long resultDelayMs, Instant acceptedAt) {
    }

    private final JdbcClient jdbc;
    private final Clock clock;
    private final String instanceId;

    public ExecutionService(JdbcClient jdbc, Clock clock, InstanceId instanceId) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.instanceId = instanceId.value();
    }

    /** Исполняет одну готовую операцию, если такая есть и не заблокирована другим исполнителем. */
    @Transactional
    public Optional<UUID> executeNext() {
        Optional<Candidate> candidate = jdbc.sql("""
                select business_key, title, result_mode, result_delay_ms, accepted_at from ext_operation
                where state = 'ACCEPTED'
                order by accepted_at, business_key
                limit 1
                for update skip locked
                """)
                .query(ExecutionService::map)
                .optional();
        candidate.ifPresent(this::execute);
        return candidate.map(Candidate::businessKey);
    }

    /**
     * Исполняет конкретную операцию, если она ещё ACCEPTED (используется режимом потери ответа). Ждёт блокировку,
     * если операцию сейчас исполняет фоновый исполнитель, и после неё видит EXECUTED.
     */
    @Transactional
    public boolean executeIfAccepted(UUID businessKey) {
        Optional<Candidate> candidate = jdbc.sql("""
                select business_key, title, result_mode, result_delay_ms, accepted_at from ext_operation
                where business_key = :bk and state = 'ACCEPTED'
                for update
                """)
                .param("bk", businessKey)
                .query(ExecutionService::map)
                .optional();
        candidate.ifPresent(this::execute);
        return candidate.isPresent();
    }

    private void execute(Candidate c) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (now.isBefore(c.acceptedAt())) {
            now = c.acceptedAt();
        }
        jdbc.sql("insert into ext_execution (business_key, executed_at, executed_by) values (:bk, :now, :by)")
                .param("bk", c.businessKey())
                .param("now", odt(now))
                .param("by", instanceId)
                .update();
        int updated = jdbc.sql("""
                update ext_operation set state = 'EXECUTED', executed_at = :now, updated_at = :now
                where business_key = :bk and state = 'ACCEPTED'
                """)
                .param("now", odt(now))
                .param("bk", c.businessKey())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Locked operation changed unexpectedly");
        }
        planResults(c, now);
        log.info("External operation executed businessKey={} resultMode={}", c.businessKey(), c.resultMode());
    }

    /** Result outbox по плану, зафиксированному при принятии. */
    private void planResults(Candidate c, Instant executedAt) {
        String details = "Executed: " + truncate(c.title(), 200);
        switch (c.resultMode()) {
            case NORMAL -> dispatch(message(c, 1, "COMPLETED", executedAt, details, false, executedAt), 1, executedAt,
                    executedAt);
            case DELAYED -> dispatch(message(c, 1, "COMPLETED", executedAt, details, false, executedAt), 1,
                    executedAt.plus(Duration.ofMillis(c.resultDelayMs())), executedAt);
            case DUPLICATE -> {
                UUID id = message(c, 1, "COMPLETED", executedAt, details, false, executedAt);
                dispatch(id, 1, executedAt, executedAt);
                dispatch(id, 2, executedAt, executedAt);
            }
            case OLD_AFTER_NEW -> {
                Instant older = c.acceptedAt().isBefore(executedAt) ? c.acceptedAt() : executedAt.minusMillis(1);
                UUID oldId = message(c, 1, "STARTED", older, "Started: " + truncate(c.title(), 200), false, executedAt);
                UUID newId = message(c, 2, "COMPLETED", executedAt, details, false, executedAt);
                dispatch(newId, 1, executedAt, executedAt);
                dispatch(oldId, 2, executedAt, executedAt);
            }
            case MALFORMED -> dispatch(message(c, 1, "COMPLETED", executedAt, details, true, executedAt), 1, executedAt,
                    executedAt);
        }
    }

    private UUID message(Candidate c, int seq, String status, Instant externalCreatedAt, String details,
            boolean malformed, Instant now) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                insert into ext_result_message (message_id, business_key, message_seq, result_status,
                                                external_created_at, details, malformed, created_at)
                values (:id, :bk, :seq, :status, :created, :details, :malformed, :now)
                """)
                .param("id", id)
                .param("bk", c.businessKey())
                .param("seq", seq)
                .param("status", status)
                .param("created", odt(externalCreatedAt))
                .param("details", details)
                .param("malformed", malformed)
                .param("now", odt(now))
                .update();
        return id;
    }

    private void dispatch(UUID messageId, int seq, Instant dueAt, Instant now) {
        jdbc.sql("""
                insert into ext_result_dispatch (message_id, business_key, dispatch_seq, state, due_at, created_at,
                                                 updated_at)
                select message_id, business_key, :seq, 'PENDING', :due, :now, :now
                from ext_result_message where message_id = :id
                """)
                .param("seq", seq)
                .param("due", odt(dueAt))
                .param("now", odt(now))
                .param("id", messageId)
                .update();
    }

    private static Candidate map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Candidate(rs.getObject("business_key", UUID.class), rs.getString("title"),
                ResultMode.valueOf(rs.getString("result_mode")), rs.getLong("result_delay_ms"),
                rs.getObject("accepted_at", OffsetDateTime.class).toInstant());
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
