package com.reliabletaskexchange.emulator.results;

import com.reliabletaskexchange.emulator.config.EmulatorProperties;
import com.reliabletaskexchange.emulator.execution.InstanceId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Короткие транзакции отправителя результатов. HTTP выполняется между {@link #claimNext()} и {@link #complete}
 * без открытой транзакции; завершение — compare-and-set по {@code dispatch_id + lease_token}.
 *
 * <p>Порядок внутри операции строгий: отправка с {@code dispatch_seq = n} не захватывается, пока не доставлены все
 * предыдущие отправки той же операции. Так OLD_AFTER_NEW действительно приходит «новое, затем старое».
 *
 * <p>Исходы попытки: {@code 2xx} — {@code DELIVERED}; временный сбой — снова {@code PENDING} с backoff (без общего
 * лимита); постоянный/протокольный отказ — терминальное {@code PARKED}, автоматически не повторяется и не
 * восстанавливается при перезапуске. Припаркованная отправка блокирует цепочку: последующие отправки той же
 * операции остаются {@code PENDING} и не обгоняют её (порядок важнее доставки «хвоста»).
 */
@Service
public class ResultDispatchTransactions {

    /** Захваченная отправка и всё, что нужно для формирования тела. */
    public record Claim(long dispatchId, UUID leaseToken, int attemptNumber, UUID messageId, UUID businessKey,
            String resultStatus, Instant externalCreatedAt, String details, boolean malformed) {
    }

    private final JdbcClient jdbc;
    private final Clock clock;
    private final EmulatorProperties.Results config;
    private final String instanceId;

    public ResultDispatchTransactions(JdbcClient jdbc, Clock clock, EmulatorProperties properties,
            InstanceId instanceId) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.config = properties.results();
        this.instanceId = instanceId.value();
    }

    /** Истёкшие lease: попытка ABANDONED, отправка снова PENDING (без лимита повторов). */
    @Transactional
    public int recoverExpired(int limit) {
        Instant now = now();
        List<long[]> expired = jdbc.sql("""
                select dispatch_id, attempt_count from ext_result_dispatch
                where state = 'IN_PROGRESS' and locked_until < :now
                order by locked_until, dispatch_id limit :limit
                for update skip locked
                """)
                .param("now", odt(now))
                .param("limit", limit)
                .query((rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)})
                .list();
        for (long[] row : expired) {
            jdbc.sql("""
                    update ext_result_send_attempt set outcome = 'ABANDONED', finished_at = :now,
                           error_code = 'LEASE_EXPIRED'
                    where dispatch_id = :id and outcome = 'IN_PROGRESS'
                    """)
                    .param("now", odt(now))
                    .param("id", row[0])
                    .update();
            jdbc.sql("""
                    update ext_result_dispatch set state = 'PENDING', lease_token = null, locked_by = null,
                           locked_until = null, due_at = :due, last_error_code = 'LEASE_EXPIRED', updated_at = :now
                    where dispatch_id = :id and state = 'IN_PROGRESS'
                    """)
                    .param("due", odt(now.plus(backoff(row[1]))))
                    .param("now", odt(now))
                    .param("id", row[0])
                    .update();
        }
        return expired.size();
    }

    @Transactional
    public Optional<Claim> claimNext() {
        Instant now = now();
        Optional<Claim> claim = jdbc.sql("""
                select d.dispatch_id, d.attempt_count, m.message_id, m.business_key, m.result_status,
                       m.external_created_at, m.details, m.malformed
                from ext_result_dispatch d join ext_result_message m on m.message_id = d.message_id
                where d.state = 'PENDING' and d.due_at <= :now
                  and not exists (select 1 from ext_result_dispatch p
                                  where p.business_key = d.business_key and p.dispatch_seq < d.dispatch_seq
                                    and p.state <> 'DELIVERED')
                order by d.due_at, d.dispatch_id
                limit 1
                for update of d skip locked
                """)
                .param("now", odt(now))
                .query((rs, n) -> new Claim(rs.getLong("dispatch_id"), UUID.randomUUID(),
                        rs.getInt("attempt_count") + 1, rs.getObject("message_id", UUID.class),
                        rs.getObject("business_key", UUID.class), rs.getString("result_status"),
                        rs.getObject("external_created_at", OffsetDateTime.class).toInstant(), rs.getString("details"),
                        rs.getBoolean("malformed")))
                .optional();
        claim.ifPresent(c -> {
            jdbc.sql("""
                    update ext_result_dispatch set state = 'IN_PROGRESS', lease_token = :lease, locked_by = :by,
                           locked_until = :until, attempt_count = :attempt, updated_at = :now
                    where dispatch_id = :id and state = 'PENDING'
                    """)
                    .param("lease", c.leaseToken())
                    .param("by", instanceId)
                    .param("until", odt(now.plus(config.leaseDuration())))
                    .param("attempt", c.attemptNumber())
                    .param("now", odt(now))
                    .param("id", c.dispatchId())
                    .update();
            jdbc.sql("""
                    insert into ext_result_send_attempt (dispatch_id, attempt_number, lease_token, outcome, started_at)
                    values (:id, :attempt, :lease, 'IN_PROGRESS', :now)
                    """)
                    .param("id", c.dispatchId())
                    .param("attempt", c.attemptNumber())
                    .param("lease", c.leaseToken())
                    .param("now", odt(now))
                    .update();
        });
        return claim;
    }

    /** {@code false} — lease устарела, ничего не изменено. */
    @Transactional
    public boolean complete(Claim claim, ResultHttpClient.SendResult result) {
        Instant now = now();
        int released = switch (result.disposition()) {
            case DELIVERED -> jdbc.sql("""
                    update ext_result_dispatch set state = 'DELIVERED', delivered_at = :now, lease_token = null,
                           locked_by = null, locked_until = null, last_error_code = null, updated_at = :now
                    where dispatch_id = :id and lease_token = :lease and state = 'IN_PROGRESS'
                    """)
                    .param("now", odt(now))
                    .param("id", claim.dispatchId())
                    .param("lease", claim.leaseToken())
                    .update();
            case RETRYABLE -> jdbc.sql("""
                    update ext_result_dispatch set state = 'PENDING', due_at = :due, lease_token = null,
                           locked_by = null, locked_until = null, last_error_code = :code, updated_at = :now
                    where dispatch_id = :id and lease_token = :lease and state = 'IN_PROGRESS'
                    """)
                    .param("due", odt(now.plus(backoff(claim.attemptNumber()))))
                    .param("code", result.errorCode())
                    .param("now", odt(now))
                    .param("id", claim.dispatchId())
                    .param("lease", claim.leaseToken())
                    .update();
            case PERMANENT -> jdbc.sql("""
                    update ext_result_dispatch set state = 'PARKED', parked_at = :now, lease_token = null,
                           locked_by = null, locked_until = null, last_error_code = :code, updated_at = :now
                    where dispatch_id = :id and lease_token = :lease and state = 'IN_PROGRESS'
                    """)
                    .param("code", result.errorCode())
                    .param("now", odt(now))
                    .param("id", claim.dispatchId())
                    .param("lease", claim.leaseToken())
                    .update();
        };
        if (released != 1) {
            return false;
        }
        jdbc.sql("""
                update ext_result_send_attempt set outcome = :outcome, finished_at = :now, http_status = :status,
                       error_code = :code
                where lease_token = :lease and outcome = 'IN_PROGRESS'
                """)
                .param("outcome", switch (result.disposition()) {
                    case DELIVERED -> "DELIVERED";
                    case RETRYABLE -> "FAILED";
                    case PERMANENT -> "REJECTED";
                })
                .param("now", odt(now))
                .param("status", result.httpStatus(), java.sql.Types.INTEGER)
                .param("code", result.errorCode(), java.sql.Types.VARCHAR)
                .param("lease", claim.leaseToken())
                .update();
        return true;
    }

    /** Capped exponential backoff без jitter: детерминирован для демонстрации и тестов. */
    Duration backoff(long attemptNumber) {
        long base = config.backoffBase().toMillis();
        long cap = config.backoffCap().toMillis();
        long exponent = Math.max(0, attemptNumber - 1);
        long delay = exponent >= 62 || base > (cap >> exponent) ? cap : Math.min(cap, base << exponent);
        return Duration.ofMillis(delay);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
