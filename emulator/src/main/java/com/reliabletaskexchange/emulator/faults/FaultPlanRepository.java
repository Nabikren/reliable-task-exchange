package com.reliabletaskexchange.emulator.faults;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Доступ к единственной строке {@code ext_fault_plan}. Расход одноразовых режимов — атомарный UPDATE:
 * CTE {@code for update} перечитывает строку после ожидания блокировки, поэтому два параллельных запроса не
 * могут оба «потратить» последний fault.
 */
@Repository
public class FaultPlanRepository {

    public record FaultPlan(DeliveryFaultMode deliveryMode, int deliveryRemaining, ResultMode resultMode,
            int resultRemaining, long resultDelayMs, long version, Instant updatedAt) {
    }

    public record ResultPlan(ResultMode mode, long delayMs) {
    }

    private final JdbcClient jdbc;

    public FaultPlanRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public FaultPlan get() {
        return jdbc.sql("""
                select delivery_mode, delivery_remaining, result_mode, result_remaining, result_delay_ms, version,
                       updated_at
                from ext_fault_plan where id = 1
                """)
                .query(FaultPlanRepository::map)
                .single();
    }

    public FaultPlan lockForUpdate() {
        return jdbc.sql("""
                select delivery_mode, delivery_remaining, result_mode, result_remaining, result_delay_ms, version,
                       updated_at
                from ext_fault_plan where id = 1 for update
                """)
                .query(FaultPlanRepository::map)
                .single();
    }

    public FaultPlan replace(DeliveryFaultMode deliveryMode, int deliveryRemaining, ResultMode resultMode,
            int resultRemaining, long resultDelayMs, Instant now) {
        return jdbc.sql("""
                update ext_fault_plan
                set delivery_mode = :deliveryMode, delivery_remaining = :deliveryRemaining,
                    result_mode = :resultMode, result_remaining = :resultRemaining,
                    result_delay_ms = :resultDelayMs, version = version + 1, updated_at = :now
                where id = 1
                returning delivery_mode, delivery_remaining, result_mode, result_remaining, result_delay_ms, version,
                          updated_at
                """)
                .param("deliveryMode", deliveryMode.name())
                .param("deliveryRemaining", deliveryRemaining)
                .param("resultMode", resultMode.name())
                .param("resultRemaining", resultRemaining)
                .param("resultDelayMs", resultDelayMs)
                .param("now", odt(now))
                .query(FaultPlanRepository::map)
                .single();
    }

    /** Расходует один запрос delivery-режима и возвращает режим, действовавший для этого запроса. */
    public DeliveryFaultMode consumeDelivery(Instant now) {
        String current = jdbc.sql("select delivery_mode from ext_fault_plan where id = 1").query(String.class).single();
        if (DeliveryFaultMode.NORMAL.name().equals(current)) {
            return DeliveryFaultMode.NORMAL;
        }
        Optional<String> consumed = jdbc.sql("""
                with cur as (
                    select delivery_mode from ext_fault_plan where id = 1 and delivery_mode <> 'NORMAL' for update
                )
                update ext_fault_plan p
                set delivery_remaining = p.delivery_remaining - 1,
                    delivery_mode = case when p.delivery_remaining <= 1 then 'NORMAL' else p.delivery_mode end,
                    version = p.version + 1, updated_at = :now
                from cur where p.id = 1
                returning cur.delivery_mode
                """)
                .param("now", odt(now))
                .query(String.class)
                .optional();
        return consumed.map(DeliveryFaultMode::valueOf).orElse(DeliveryFaultMode.NORMAL);
    }

    /** Расходует одну операцию result-режима; возвращает режим и задержку, фиксируемые для операции. */
    public ResultPlan consumeResult(Instant now) {
        String current = jdbc.sql("select result_mode from ext_fault_plan where id = 1").query(String.class).single();
        if (ResultMode.NORMAL.name().equals(current)) {
            return new ResultPlan(ResultMode.NORMAL, 0);
        }
        Optional<ResultPlan> consumed = jdbc.sql("""
                with cur as (
                    select result_mode, result_delay_ms from ext_fault_plan
                    where id = 1 and result_mode <> 'NORMAL' for update
                )
                update ext_fault_plan p
                set result_remaining = p.result_remaining - 1,
                    result_mode = case when p.result_remaining <= 1 then 'NORMAL' else p.result_mode end,
                    version = p.version + 1, updated_at = :now
                from cur where p.id = 1
                returning cur.result_mode, cur.result_delay_ms
                """)
                .param("now", odt(now))
                .query((rs, n) -> {
                    ResultMode mode = ResultMode.valueOf(rs.getString("result_mode"));
                    return new ResultPlan(mode, mode == ResultMode.DELAYED ? rs.getLong("result_delay_ms") : 0);
                })
                .optional();
        return consumed.orElse(new ResultPlan(ResultMode.NORMAL, 0));
    }

    private static FaultPlan map(ResultSet rs, int n) throws SQLException {
        return new FaultPlan(DeliveryFaultMode.valueOf(rs.getString("delivery_mode")), rs.getInt("delivery_remaining"),
                ResultMode.valueOf(rs.getString("result_mode")), rs.getInt("result_remaining"),
                rs.getLong("result_delay_ms"), rs.getLong("version"),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
