package com.reliabletaskexchange.emulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.emulator.execution.ExecutionService;
import com.reliabletaskexchange.emulator.results.ResultDispatchTransactions;
import com.reliabletaskexchange.emulator.results.ResultHttpClient;
import com.reliabletaskexchange.emulator.support.EmulatorHttp;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.TaskPayload;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Принятая, но не исполненная операция, попытки и fault plan переживают полный перезапуск эмулятора; падение
 * посреди исполнения откатывается и не теряет операцию. Два независимых запуска Spring Boot над одной БД.
 */
@Testcontainers
class EmulatorRestartIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            System.getProperty("testcontainers.postgres.image", "postgres:17.12-alpine"))
            .asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("emulator").withUsername("emulator").withPassword("emulator-test");

    @Test
    void acceptedOperationSurvivesRestartAndCrashDuringExecution() throws Exception {
        TaskPayload task = TaskPayload.random("CRASH-PROBE рестарт");
        try (ConfigurableApplicationContext first = start()) {
            EmulatorHttp http = new EmulatorHttp(port(first));
            assertThat(http.submit(task).status()).isEqualTo(202);
            assertThat(http.put("/api/control/fault-plan", "{\"deliveryMode\": \"TEMPORARY_ERROR\","
                    + " \"deliveryRemaining\": 7, \"resultMode\": \"DELAYED\", \"resultRemaining\": 3,"
                    + " \"resultDelayMs\": 1500}").status()).isEqualTo(200);
        }
        assertThat(scalar("select state from ext_operation where business_key = '" + task.businessKey() + "'"))
                .isEqualTo("ACCEPTED");

        try (ConfigurableApplicationContext second = start()) {
            EmulatorHttp http = new EmulatorHttp(port(second));
            var plan = http.get("/api/control/fault-plan");
            assertThat(plan.<String>json("$.deliveryMode")).isEqualTo("TEMPORARY_ERROR");
            assertThat(plan.<Integer>json("$.deliveryRemaining")).isEqualTo(7);
            assertThat(plan.<String>json("$.resultMode")).isEqualTo("DELAYED");
            assertThat(http.get("/api/diagnostics/operations/" + task.businessKey()).<Integer>json(
                    "$.operation.attemptCount")).isEqualTo(1);

            // Падение посреди транзакции исполнения (сбой при записи result outbox) откатывает её целиком.
            execute("""
                    create function crash_probe() returns trigger language plpgsql as $$
                    begin raise exception 'injected crash during execution'; end $$""");
            execute("create trigger crash_probe before insert on ext_result_dispatch for each row"
                    + " execute function crash_probe()");
            ExecutionService execution = second.getBean(ExecutionService.class);
            assertThatThrownBy(execution::executeNext).hasMessageContaining("injected crash");
            assertThat(scalar("select state from ext_operation where business_key = '" + task.businessKey() + "'"))
                    .isEqualTo("ACCEPTED");
            assertThat(scalar("select count(*) from ext_execution")).isEqualTo("0");
            execute("drop trigger crash_probe on ext_result_dispatch");
            execute("drop function crash_probe()");

            assertThat(execution.executeNext()).contains(task.businessKey());
            assertThat(execution.executeNext()).isEmpty();
            assertThat(http.get("/api/diagnostics/operations/" + task.businessKey() + "/execution-count")
                    .<Integer>json("$.executionCount")).isEqualTo(1);

            // Постоянный отказ получателя паркует result dispatch.
            ResultDispatchTransactions transactions = second.getBean(ResultDispatchTransactions.class);
            ResultDispatchTransactions.Claim claim = transactions.claimNext().orElseThrow();
            assertThat(transactions.complete(claim, new ResultHttpClient.SendResult(
                    ResultHttpClient.Disposition.PERMANENT, 422, "HTTP_422"))).isTrue();
        }

        // После перезапуска PARKED не возвращается в очередь: ни восстановлением lease, ни захватом.
        try (ConfigurableApplicationContext third = start()) {
            ResultDispatchTransactions transactions = third.getBean(ResultDispatchTransactions.class);
            assertThat(transactions.recoverExpired(100)).isZero();
            assertThat(transactions.claimNext()).isEmpty();
            var detail = new EmulatorHttp(port(third)).get("/api/diagnostics/operations/" + task.businessKey());
            assertThat(detail.<String>json("$.dispatches[0].state")).isEqualTo("PARKED");
            assertThat(detail.<String>json("$.dispatches[0].lastErrorCode")).isEqualTo("HTTP_422");
            assertThat(detail.<Integer>json("$.dispatches[0].attemptCount")).isEqualTo(1);
        }
        assertThat(scalar("select count(*) from ext_execution where business_key = '" + task.businessKey() + "'"))
                .isEqualTo("1");
        assertThat(scalar("select string_agg(version, ',' order by installed_rank) from flyway_schema_history"))
                .isEqualTo("1,2,3");
    }

    private static ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(EmulatorApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--rte.emulator.execution.enabled=false",
                "--rte.emulator.results.enabled=false",
                "--LOG_FORMAT=json");
    }

    private static int port(ConfigurableApplicationContext context) {
        return Integer.parseInt(context.getEnvironment().getRequiredProperty("local.server.port"));
    }

    private static String scalar(String sql) throws Exception {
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
