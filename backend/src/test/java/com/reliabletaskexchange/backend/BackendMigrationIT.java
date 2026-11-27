package com.reliabletaskexchange.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.reliabletaskexchange.backend.support.PostgresTestcontainersConfiguration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** Smoke-тест на реальном PostgreSQL (Testcontainers): миграции, seed, health и роли с BCrypt-паролями из БД. */
@SpringBootTest(properties = "rte.security.demo-users.enabled=true")
@AutoConfigureMockMvc
@Import(PostgresTestcontainersConfiguration.class)
class BackendMigrationIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MockMvc mvc;

    @Test
    void flywayAppliedAllMigrationsSuccessfully() {
        List<Map<String, Object>> history = jdbc.queryForList(
                "select version, success from flyway_schema_history where version is not null order by installed_rank");
        assertThat(history).hasSize(6);
        assertThat(history.get(0)).containsEntry("version", "1").containsEntry("success", true);
        assertThat(history.get(1)).containsEntry("version", "2").containsEntry("success", true);
        assertThat(history.get(2)).containsEntry("version", "3").containsEntry("success", true);
        assertThat(history.get(3)).containsEntry("version", "4").containsEntry("success", true);
        assertThat(history.get(4)).containsEntry("version", "5").containsEntry("success", true);
        assertThat(history.get(5)).containsEntry("version", "6").containsEntry("success", true);
    }

    @Test
    void seedContainsOnlyTwoDemoUsersWithInternalRoleCodes() {
        List<String> rows = jdbc.queryForList("select username || ':' || role from demo_user order by id", String.class);
        assertThat(rows).containsExactly("initiator:INITIATOR", "operator:OPERATOR");
        Integer plainPasswords = jdbc.queryForObject(
                "select count(*) from demo_user where password_hash not like '{bcrypt}$2%'", Integer.class);
        assertThat(plainPasswords).isZero();
    }

    @Test
    void timestampsAreStoredAsTimestamptz() {
        String type = jdbc.queryForObject("""
                select data_type from information_schema.columns
                where table_schema = 'public' and table_name = 'demo_user' and column_name = 'created_at'""",
                String.class);
        assertThat(type).isEqualTo("timestamp with time zone");
    }

    @Test
    void backendSchemaHasNoEmulatorTables() {
        List<String> tables = jdbc.queryForList(
                "select table_name from information_schema.tables where table_schema = 'public' order by table_name",
                String.class);
        assertThat(tables).containsExactly("demo_user", "flyway_schema_history", "task", "task_audit_event",
                "task_delivery_attempt", "task_idempotency", "task_incident", "task_operator_action", "task_outbox",
                "task_reconciliation_run", "task_result_message", "task_result_receipt", "task_result_state");
    }

    @Test
    void healthReportsDatabaseUp() throws Exception {
        mvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.database").value("UP"));
    }

    @Test
    void seededCredentialsEnforceRolesOnServer() throws Exception {
        mvc.perform(get("/api/initiator/access-probe").with(httpBasic("initiator", "initiator-demo")))
                .andExpect(status().isOk());
        mvc.perform(get("/api/operator/access-probe").with(httpBasic("initiator", "initiator-demo")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/operator/access-probe").with(httpBasic("operator", "operator-demo")))
                .andExpect(status().isOk());
        mvc.perform(get("/api/initiator/access-probe").with(httpBasic("operator", "operator-demo")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/me").with(httpBasic("operator", "wrong-password")))
                .andExpect(status().isUnauthorized());
    }
}
