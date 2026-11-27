package com.reliabletaskexchange.emulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.reliabletaskexchange.emulator.support.PostgresTestcontainersConfiguration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** Smoke-тест на реальном PostgreSQL (Testcontainers): собственная история миграций эмулятора. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestcontainersConfiguration.class)
class EmulatorMigrationIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MockMvc mvc;

    @Test
    void flywayAppliedOwnMigrationsSuccessfully() {
        List<Map<String, Object>> history = jdbc.queryForList("select version, description, success"
                + " from flyway_schema_history where version is not null order by installed_rank");
        assertThat(history).hasSize(3);
        assertThat(history.get(0))
                .containsEntry("version", "1")
                .containsEntry("description", "emulator settings")
                .containsEntry("success", true);
        assertThat(history.get(1))
                .containsEntry("version", "2")
                .containsEntry("description", "external operations faults results")
                .containsEntry("success", true);
        assertThat(history.get(2))
                .containsEntry("version", "3")
                .containsEntry("description", "result dispatch parked")
                .containsEntry("success", true);
    }

    @Test
    void emulatorSchemaHasNoBackendTables() {
        List<String> tables = jdbc.queryForList(
                "select table_name from information_schema.tables where table_schema = 'public' order by table_name",
                String.class);
        assertThat(tables).containsExactly("emulator_setting", "ext_delivery_attempt", "ext_execution",
                "ext_fault_plan", "ext_ingress_event", "ext_operation", "ext_result_dispatch", "ext_result_message",
                "ext_result_send_attempt", "flyway_schema_history");
        assertThat(tables).noneMatch(t -> t.startsWith("task") || t.equals("demo_user"));
    }

    @Test
    void healthAndSettingsAreServedFromOwnDatabase() throws Exception {
        mvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.database").value("UP"));
        mvc.perform(get("/api/settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key").value("instance.label"));
    }
}
