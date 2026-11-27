package com.reliabletaskexchange.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.backend.support.PostgresContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** V3 применяется поверх реальной схемы C02 (V1+V2) с существующими task/outbox/audit строками. */
@Testcontainers
class DeliverySchemaUpgradeIT {

    @Container
    static final PostgreSQLContainer POSTGRES = PostgresContainers.backend();

    private static final String TASK = "00000000-0000-0000-0000-0000000000a1";
    private static final String BK = "00000000-0000-0000-0000-0000000000b1";

    @Test
    void v3UpgradesC02SchemaWithExistingRows() throws Exception {
        assertThat(flyway("2").migrate().migrationsExecuted).isEqualTo(2);
        String v2Checksum = query("select checksum from flyway_schema_history where version = '2'");
        execute("insert into task (task_id, business_key, initiator_id, title, description, status, created_at, updated_at)"
                + " values ('" + TASK + "', '" + BK + "', 1, 'C02 task', 'D', 'PENDING_DELIVERY',"
                + " '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z')");
        execute("insert into task_audit_event (task_id, event_type, actor_user_id, actor_role, occurred_at)"
                + " values ('" + TASK + "', 'TASK_CREATED', 1, 'INITIATOR', '2026-11-01T10:00:00Z')");
        execute("insert into task_outbox (task_id, business_key, message_type, schema_version, payload, status,"
                + " available_at, created_at) values ('" + TASK + "', '" + BK + "', 'TASK_DELIVERY', 1,"
                + " '{\"schemaVersion\": 1}', 'PENDING', '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z')");

        MigrateResult upgrade = flyway("3").migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("3");
        assertThat(query("select checksum from flyway_schema_history where version = '2'")).isEqualTo(v2Checksum);
        assertThat(query("select status || '/' || attempt_count || '/' || manual_retry_pending || '/'"
                + " || (updated_at = created_at) || '/' || coalesce(lease_token::text, 'none') from task_outbox"))
                .isEqualTo("PENDING/0/false/true/none");
        assertThat(query("select status from task where task_id = '" + TASK + "'")).isEqualTo("PENDING_DELIVERY");
        assertThat(query("select count(*) from task_audit_event")).isEqualTo("1");

        // Новые ограничения защищают инварианты.
        assertThatThrownBy(() -> execute("update task_outbox set status = 'IN_PROGRESS'"))
                .hasMessageContaining("task_outbox_lease_check");
        assertThatThrownBy(() -> execute("update task_outbox set status = 'DONE'"))
                .hasMessageContaining("task_outbox_status_check");
        assertThatThrownBy(() -> execute("update task set status = 'COMPLETED'"))
                .hasMessageContaining("task_status_check");
        execute("update task_outbox set status = 'IN_PROGRESS', lease_token = gen_random_uuid(), locked_by = 'w',"
                + " locked_until = now() + interval '30 seconds', attempt_count = 1, updated_at = now()");
        execute("insert into task_delivery_attempt (attempt_id, outbox_id, task_id, business_key, attempt_number,"
                + " trigger_type, outcome, lease_token, worker_id, started_at) select gen_random_uuid(), outbox_id,"
                + " task_id, business_key, 1, 'AUTOMATIC', 'IN_PROGRESS', lease_token, 'w', now() from task_outbox");
        assertThatThrownBy(() -> execute("insert into task_delivery_attempt (attempt_id, outbox_id, task_id,"
                + " business_key, attempt_number, trigger_type, outcome, lease_token, worker_id, started_at)"
                + " select gen_random_uuid(), outbox_id, task_id, business_key, 2, 'AUTOMATIC', 'IN_PROGRESS',"
                + " gen_random_uuid(), 'w', now() from task_outbox")).hasMessageContaining("task_delivery_attempt_open_uk");
        assertThatThrownBy(() -> execute("insert into task_delivery_attempt (attempt_id, outbox_id, task_id,"
                + " business_key, attempt_number, trigger_type, outcome, lease_token, worker_id, started_at, finished_at)"
                + " select gen_random_uuid(), outbox_id, task_id, gen_random_uuid(), 3, 'AUTOMATIC', 'UNKNOWN',"
                + " gen_random_uuid(), 'w', now(), now() from task_outbox")).hasMessageContaining("task_delivery_attempt_task_fk");
        execute("insert into task_audit_event (task_id, event_type, actor_role, occurred_at)"
                + " values ('" + TASK + "', 'DELIVERY_ATTEMPT_STARTED', 'SYSTEM', now())");
        assertThatThrownBy(() -> execute("insert into task_audit_event (task_id, event_type, actor_role, occurred_at)"
                + " values ('" + TASK + "', 'TASK_COMPLETED', 'SYSTEM', now())"))
                .hasMessageContaining("task_audit_event_type_check");

        // Повторный migrate до V3 ничего не делает (V4 проверяет ResultSchemaUpgradeIT).
        assertThat(flyway("3").migrate().migrationsExecuted).isZero();
    }

    private static Flyway flyway(String target) {
        var config = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            config.target(target);
        }
        return config.load();
    }

    private static String query(String sql) throws Exception {
        try (Connection c = connection(); ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void execute(String sql) throws Exception {
        try (Connection c = connection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static Connection connection() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
