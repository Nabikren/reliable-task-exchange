package com.reliabletaskexchange.backend.result;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.backend.BackendApplication;
import com.reliabletaskexchange.backend.support.PostgresContainers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Inbox, проекция результата, операторское закрытие и снимок сверки переживают полный перезапуск приложения;
 * повтор того же результата после рестарта — по-прежнему дубль. Используются seed-учётки V1.
 */
@Testcontainers
class ResultRestartIT {

    @Container
    static final PostgreSQLContainer POSTGRES = PostgresContainers.backend();

    private static final String INITIATOR = "initiator:initiator-demo"; // демо-учётка V1, gitleaks:allow
    private static final String OPERATOR = "operator:operator-demo"; // демо-учётка V1, gitleaks:allow

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Test
    void resultResolutionAndReconciliationSurviveRestart() throws Exception {
        String completed;
        String taskId;
        String resolvedTask;
        String runId;
        try (ConfigurableApplicationContext first = start()) {
            int port = port(first);
            taskId = create(port, "Результат после рестарта");
            String bk = scalar("select business_key::text from task where task_id = '" + taskId + "'");
            completed = "{\"schemaVersion\":1,\"messageId\":\"" + UUID.randomUUID() + "\",\"businessKey\":\"" + bk
                    + "\",\"resultStatus\":\"COMPLETED\",\"externalCreatedAt\":\"2033-01-01T10:00:00Z\","
                    + "\"details\":\"Готово\"}";
            assertThat(send(port, "/api/external/results", null, completed, null).statusCode()).isEqualTo(202);

            // Задание с открытым инцидентом (как после запаркованной доставки) закрывается оператором.
            resolvedTask = create(port, "Закрыть до рестарта");
            exec("update task_outbox set status = 'PARKED', updated_at = now() where task_id = '" + resolvedTask + "'");
            exec("insert into task_incident (task_id, generation, state, open_reason, opened_at) values ('"
                    + resolvedTask + "', 1, 'OPEN', 'DELIVERY_PARKED', now())");
            assertThat(send(port, "/api/operator/tasks/" + resolvedTask + "/resolve-without-result", OPERATOR,
                    "{\"reason\":\"Закрыто\"}", "restart-key").statusCode()).isEqualTo(200);

            // Внешний сервис недоступен (порт 9 на loopback): явный исход сверки, не 500.
            HttpResponse<String> run = send(port, "/api/operator/tasks/" + taskId + "/reconciliations", OPERATOR, "",
                    null);
            assertThat(run.statusCode()).isEqualTo(201);
            runId = JsonPath.read(run.body(), "$.runId");
            assertThat(JsonPath.<String>read(run.body(), "$.status")).isEqualTo("EXTERNAL_UNAVAILABLE");
        }

        try (ConfigurableApplicationContext second = start()) {
            int port = port(second);
            HttpResponse<String> replay = send(port, "/api/external/results", null, completed, null);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(JsonPath.<String>read(replay.body(), "$.outcome")).isEqualTo("DUPLICATE");
            HttpResponse<String> report = get(port, "/api/initiator/reports/completed", INITIATOR);
            assertThat(JsonPath.<java.util.List<String>>read(report.body(), "$.items[*].taskId")).containsExactly(taskId);
            HttpResponse<String> resolved = get(port, "/api/initiator/tasks/" + resolvedTask, INITIATOR);
            assertThat(JsonPath.<String>read(resolved.body(), "$.businessStatus")).isEqualTo("CLOSED_WITHOUT_RESULT");
            assertThat(send(port, "/api/operator/tasks/" + resolvedTask + "/resolve-without-result", OPERATOR,
                    "{\"reason\":\"Закрыто\"}", "restart-key").headers().firstValue("Idempotent-Replayed"))
                    .contains("true");
            assertThat(get(port, "/api/operator/reconciliations/" + runId, OPERATOR).statusCode()).isEqualTo(200);
        }
        assertThat(scalar("select count(*) from task_result_receipt")).isEqualTo("2");
        assertThat(scalar("select count(*) from task_result_message")).isEqualTo("1");
        assertThat(scalar("select count(*) from task_audit_event where event_type = 'EXECUTION_CONFIRMED'")).isEqualTo("1");
    }

    private static ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(BackendApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--rte.security.demo-users.enabled=true",
                "--rte.reconciliation.emulator-base-url=http://127.0.0.1:9",
                "--rte.reconciliation.connect-timeout=300ms",
                "--rte.reconciliation.request-timeout=300ms",
                "--LOG_FORMAT=json");
    }

    private static int port(ConfigurableApplicationContext context) {
        return Integer.parseInt(context.getEnvironment().getRequiredProperty("local.server.port"));
    }

    private String create(int port, String title) throws Exception {
        HttpResponse<String> created = send(port, "/api/initiator/tasks", INITIATOR,
                "{\"title\":\"" + title + "\",\"description\":\"D\"}", "create-" + UUID.randomUUID());
        assertThat(created.statusCode()).isEqualTo(201);
        return JsonPath.read(created.body(), "$.task.taskId");
    }

    private HttpResponse<String> send(int port, String path, String credentials, String body, String key)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (credentials != null) {
            builder.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    credentials.getBytes(StandardCharsets.UTF_8)));
        }
        if (key != null) {
            builder.header("Idempotency-Key", key);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(int port, String path, String credentials) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                        credentials.getBytes(StandardCharsets.UTF_8)))
                .GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void exec(String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            c.createStatement().execute(sql);
        }
    }

    private static String scalar(String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
                ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
