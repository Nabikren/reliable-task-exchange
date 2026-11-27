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

/** V2 применяется поверх существующей схемы C01 (только V1) и сохраняет её данные. */
@Testcontainers
class TaskSchemaUpgradeIT {

    @Container
    static final PostgreSQLContainer POSTGRES = PostgresContainers.backend();

    @Test
    void v2UpgradesExistingC01SchemaWithoutTouchingIt() throws Exception {
        MigrateResult c01 = flyway("1").migrate();
        assertThat(c01.migrationsExecuted).isEqualTo(1);
        String v1Checksum = query("select checksum from flyway_schema_history where version = '1'");
        String v1InstalledOn = query("select installed_on from flyway_schema_history where version = '1'");
        assertThat(query("select coalesce(to_regclass('public.task')::text, 'absent')")).isEqualTo("absent");
        // Данные, появившиеся на C01 после установки.
        execute("update demo_user set display_name = 'Изменено на C01' where username = 'operator'");

        MigrateResult upgrade = flyway(null).migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("2");
        assertThat(query("select checksum from flyway_schema_history where version = '1'")).isEqualTo(v1Checksum);
        assertThat(query("select installed_on from flyway_schema_history where version = '1'"))
                .isEqualTo(v1InstalledOn);
        assertThat(query("select string_agg(username || ':' || display_name, ',' order by id) from demo_user"))
                .isEqualTo("initiator:Демо-инициатор,operator:Изменено на C01");
        assertThat(query("select string_agg(version || ':' || success, ',' order by installed_rank)"
                + " from flyway_schema_history")).isEqualTo("1:true,2:true");

        // Новая схема работает с существующими пользователями и соблюдает ограничения.
        execute("""
                insert into task (task_id, business_key, initiator_id, title, description, status, created_at, updated_at)
                values ('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000002', 1,
                        'T', 'D', 'PENDING_DELIVERY', now(), now())""");
        assertThatThrownBy(() -> execute("""
                insert into task (task_id, business_key, initiator_id, title, description, status, created_at, updated_at)
                values ('00000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-000000000002', 1,
                        'T', 'D', 'PENDING_DELIVERY', now(), now())""")).hasMessageContaining("task_business_key_uk");
        assertThatThrownBy(() -> execute("""
                insert into task (task_id, business_key, initiator_id, title, description, status, created_at, updated_at)
                values ('00000000-0000-0000-0000-000000000004', '00000000-0000-0000-0000-000000000005', 1,
                        ' T', 'D', 'PENDING_DELIVERY', now(), now())""")).hasMessageContaining("task_title_check");
        assertThatThrownBy(() -> execute("""
                insert into task (task_id, business_key, initiator_id, title, description, status, created_at, updated_at)
                values ('00000000-0000-0000-0000-000000000006', '00000000-0000-0000-0000-000000000007', 1,
                        'T', 'D', 'DONE', now(), now())""")).hasMessageContaining("task_status_check");
        assertThatThrownBy(() -> execute("""
                insert into task_idempotency (initiator_id, idempotency_key, fingerprint_version, request_fingerprint,
                                              task_id, created_at)
                values (2, 'k', 1, repeat('a', 64), '00000000-0000-0000-0000-000000000001', now())"""))
                .hasMessageContaining("task_idempotency_task_fk");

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
