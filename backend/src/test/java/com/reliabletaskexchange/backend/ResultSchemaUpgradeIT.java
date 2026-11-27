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

/**
 * V4 применяется поверх реальной схемы C03 (V1..V3) с существующими заданиями, outbox, попытками и
 * операторскими действиями; запаркованная доставка становится открытым инцидентом; {@code flyway validate}.
 */
@Testcontainers
class ResultSchemaUpgradeIT {

    @Container
    static final PostgreSQLContainer POSTGRES = PostgresContainers.backend();

    private static final String PARKED = "00000000-0000-0000-0000-0000000000a1";
    private static final String PARKED_BK = "00000000-0000-0000-0000-0000000000b1";
    private static final String ACKED = "00000000-0000-0000-0000-0000000000a2";
    private static final String ACKED_BK = "00000000-0000-0000-0000-0000000000b2";

    @Test
    void v4UpgradesC03SchemaWithExistingRowsAndValidates() throws Exception {
        assertThat(flyway("3").migrate().migrationsExecuted).isEqualTo(3);
        String v3Checksum = query("select checksum from flyway_schema_history where version = '3'");
        for (String[] t : new String[][] {{PARKED, PARKED_BK, "DELIVERY_PROBLEM", "PARKED"},
                {ACKED, ACKED_BK, "DELIVERY_ACCEPTED", "ACKNOWLEDGED"}}) {
            execute("insert into task (task_id, business_key, initiator_id, title, description, status, created_at,"
                    + " updated_at) values ('" + t[0] + "', '" + t[1] + "', 1, 'C03 task', 'D', '" + t[2] + "',"
                    + " '2026-11-01T10:00:00Z', '2026-11-01T10:05:00Z')");
            execute("insert into task_outbox (task_id, business_key, message_type, schema_version, payload, status,"
                    + " available_at, created_at, updated_at, attempt_count, acknowledged_at) values ('" + t[0] + "', '"
                    + t[1] + "', 'TASK_DELIVERY', 1, '{}', '" + t[3] + "', '2026-11-01T10:00:00Z',"
                    + " '2026-11-01T10:00:00Z', '2026-11-01T10:05:00Z', 1, "
                    + (t[3].equals("ACKNOWLEDGED") ? "'2026-11-01T10:05:00Z'" : "null") + ")");
        }
        execute("insert into task_operator_action (operator_id, idempotency_key, action_type, task_id,"
                + " fingerprint_version, request_fingerprint, reason, previous_status, scheduled_at, created_at)"
                + " values (2, 'old-key', 'MANUAL_RETRY', '" + PARKED + "', 1, repeat('a', 64), 'Старый повтор',"
                + " 'PARKED', now(), now())");

        MigrateResult upgrade = flyway(null).migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("4");
        flyway(null).validate();
        assertThat(query("select checksum from flyway_schema_history where version = '3'")).isEqualTo(v3Checksum);
        assertThat(query("select string_agg(task_id::text || ':' || generation || ':' || state || ':' || open_reason,"
                + " ',') from task_incident")).isEqualTo(PARKED + ":1:OPEN:DELIVERY_PARKED");
        assertThat(query("select action_type || '/' || coalesce(incident_id::text, '-') from task_operator_action"))
                .isEqualTo("MANUAL_RETRY/-");
        assertThat(query("select count(*) from task_result_state")).isEqualTo("0");

        // Новые инварианты на уровне БД.
        assertThatThrownBy(() -> execute("insert into task_incident (task_id, generation, state, open_reason, opened_at)"
                + " values ('" + PARKED + "', 2, 'OPEN', 'DELIVERY_PARKED', now())"))
                .hasMessageContaining("task_incident_open_uk");
        assertThatThrownBy(() -> execute("update task_incident set state = 'RESOLVED_WITHOUT_RESULT', closed_at = now(),"
                + " close_code = 'X'")).hasMessageContaining("task_incident_resolution_check");
        execute("update task_incident set state = 'AUTO_CLOSED', closed_at = now(), close_code = 'DELIVERY_ACCEPTED'");
        assertThatThrownBy(() -> execute("update task_incident set close_code = 'OTHER'"))
                .hasMessageContaining("already closed");
        assertThatThrownBy(() -> execute("insert into task_operator_action (operator_id, idempotency_key, action_type,"
                + " task_id, fingerprint_version, request_fingerprint, reason, previous_status, scheduled_at,"
                + " created_at) values (2, 'k2', 'RESOLVE_WITHOUT_RESULT', '" + PARKED + "', 1, repeat('b', 64), 'r',"
                + " 'PARKED', now(), now())")).hasMessageContaining("task_operator_action_incident_check");
        assertThatThrownBy(() -> execute("insert into task_audit_event (task_id, event_type, actor_role, occurred_at)"
                + " values ('" + ACKED + "', 'TASK_COMPLETED', 'SYSTEM', now())"))
                .hasMessageContaining("task_audit_event_type_check");
        assertThat(query("select count(*) from information_schema.columns where table_schema = 'public'"
                + " and data_type = 'timestamp without time zone' and table_name like 'task%'")).isEqualTo("0");
        assertThat(flyway(null).migrate().migrationsExecuted).isZero();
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
