package com.reliabletaskexchange.emulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** V2 эмулятора применяется поверх существующей V1 и проходит {@code flyway validate}. */
@Testcontainers
class EmulatorSchemaUpgradeIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            System.getProperty("testcontainers.postgres.image", "postgres:17.12-alpine"))
            .asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("emulator").withUsername("emulator").withPassword("emulator-test");

    @Test
    void v2UpgradesExistingV1AndValidates() throws Exception {
        assertThat(flyway("1").migrate().migrationsExecuted).isEqualTo(1);
        String v1Checksum = query("select checksum from flyway_schema_history where version = '1'");
        execute("insert into emulator_setting (setting_key, setting_value) values ('custom.key', 'kept')");

        var upgrade = flyway(null).migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("2");
        flyway(null).validate();
        assertThat(query("select checksum from flyway_schema_history where version = '1'")).isEqualTo(v1Checksum);
        assertThat(query("select setting_value from emulator_setting where setting_key = 'custom.key'")).isEqualTo("kept");
        assertThat(query("select delivery_mode || '/' || result_mode || '/' || version from ext_fault_plan"))
                .isEqualTo("NORMAL/NORMAL/1");
        assertThat(query("select count(*) from information_schema.columns where table_schema = 'public'"
                + " and data_type = 'timestamp without time zone' and table_name like 'ext_%'")).isEqualTo("0");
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
