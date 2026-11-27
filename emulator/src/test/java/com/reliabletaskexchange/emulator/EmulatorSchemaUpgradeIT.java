package com.reliabletaskexchange.emulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** V2 эмулятора применяется поверх существующей V1, V3 — поверх существующей V2 с данными; {@code flyway validate}. */
@Testcontainers
class EmulatorSchemaUpgradeIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            System.getProperty("testcontainers.postgres.image", "postgres:17.12-alpine"))
            .asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("emulator").withUsername("emulator").withPassword("emulator-test");

    @BeforeEach
    void cleanSchema() throws Exception {
        execute("drop schema public cascade; create schema public");
    }

    @Test
    void v2UpgradesExistingV1AndValidates() throws Exception {
        assertThat(flyway("1").migrate().migrationsExecuted).isEqualTo(1);
        String v1Checksum = query("select checksum from flyway_schema_history where version = '1'");
        execute("insert into emulator_setting (setting_key, setting_value) values ('custom.key', 'kept')");

        var upgrade = flyway("2").migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("2");
        flyway("2").validate();
        assertThat(query("select checksum from flyway_schema_history where version = '1'")).isEqualTo(v1Checksum);
        assertThat(query("select setting_value from emulator_setting where setting_key = 'custom.key'")).isEqualTo("kept");
        assertThat(query("select delivery_mode || '/' || result_mode || '/' || version from ext_fault_plan"))
                .isEqualTo("NORMAL/NORMAL/1");
        assertThat(query("select count(*) from information_schema.columns where table_schema = 'public'"
                + " and data_type = 'timestamp without time zone' and table_name like 'ext_%'")).isEqualTo("0");
        assertThat(flyway("2").migrate().migrationsExecuted).isZero();
    }

    @Test
    void v3UpgradesExistingV2WithResultDataAndValidates() throws Exception {
        assertThat(flyway("2").migrate().migrationsExecuted).isEqualTo(2);
        String v2Checksum = query("select checksum from flyway_schema_history where version = '2'");
        execute("""
                insert into ext_operation (business_key, task_id, schema_version, title, description,
                                           payload_fingerprint, state, result_mode, result_delay_ms, accepted_at,
                                           updated_at, executed_at)
                values ('00000000-0000-0000-0000-0000000000b1', '00000000-0000-0000-0000-0000000000a1', 1, 'old',
                        'old description', repeat('a', 64), 'EXECUTED', 'DUPLICATE', 0, now(), now(), now());
                insert into ext_result_message (message_id, business_key, message_seq, result_status,
                                                external_created_at, details, malformed, created_at)
                values ('00000000-0000-0000-0000-0000000000c1', '00000000-0000-0000-0000-0000000000b1', 1,
                        'COMPLETED', now(), 'done', false, now());
                insert into ext_result_dispatch (message_id, business_key, dispatch_seq, state, due_at, attempt_count,
                                                 last_error_code, delivered_at, created_at, updated_at)
                values ('00000000-0000-0000-0000-0000000000c1', '00000000-0000-0000-0000-0000000000b1', 1,
                        'DELIVERED', now(), 1, null, now(), now(), now()),
                       ('00000000-0000-0000-0000-0000000000c1', '00000000-0000-0000-0000-0000000000b1', 2,
                        'PENDING', now(), 1, 'HTTP_503', null, now(), now());
                insert into ext_result_send_attempt (dispatch_id, attempt_number, lease_token, outcome, started_at,
                                                     finished_at, http_status, error_code)
                select dispatch_id, 1, gen_random_uuid(), 'FAILED', now(), now(), 503, 'HTTP_503'
                from ext_result_dispatch where dispatch_seq = 2""");

        var upgrade = flyway(null).migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("3");
        flyway(null).validate();
        assertThat(query("select checksum from flyway_schema_history where version = '2'")).isEqualTo(v2Checksum);
        assertThat(query("select string_agg(state || ':' || coalesce(last_error_code, '-') || ':'"
                + " || (parked_at is null), ',' order by dispatch_seq) from ext_result_dispatch"))
                .isEqualTo("DELIVERED:-:true,PENDING:HTTP_503:true");
        assertThat(query("select outcome from ext_result_send_attempt")).isEqualTo("FAILED");
        // Новое терминальное состояние и исход попытки допустимы только согласованно.
        execute("update ext_result_dispatch set state = 'PARKED', parked_at = now(), last_error_code = 'HTTP_400'"
                + " where dispatch_seq = 2");
        assertThat(query("select count(*) from ext_result_dispatch where state = 'PARKED'")).isEqualTo("1");
        assertThat(failure("update ext_result_dispatch set parked_at = null where dispatch_seq = 2"))
                .contains("ext_result_dispatch_parked_check");
        assertThat(failure("update ext_result_dispatch set state = 'LOST', parked_at = null where dispatch_seq = 2"))
                .contains("ext_result_dispatch_state_check");
        assertThat(query("select count(*) from information_schema.columns where table_schema = 'public'"
                + " and data_type = 'timestamp without time zone' and table_name like 'ext_%'")).isEqualTo("0");
        assertThat(flyway(null).migrate().migrationsExecuted).isZero();
    }

    private static String failure(String sql) {
        try {
            execute(sql);
            return "no failure";
        } catch (Exception ex) {
            return String.valueOf(ex.getMessage());
        }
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
