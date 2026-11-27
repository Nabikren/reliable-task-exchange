package com.reliabletaskexchange.backend.task;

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
 * Данные и результат идемпотентного повтора переживают полный перезапуск приложения: два независимых
 * запуска Spring Boot над одной и той же PostgreSQL. Используются seed-учётки V1.
 */
@Testcontainers
class TaskRestartIT {

    @Container
    static final PostgreSQLContainer POSTGRES = PostgresContainers.backend();

    private static final String DEMO_INITIATOR = "initiator";
    private static final String DEMO_INITIATOR_PASSWORD = "initiator-demo"; // демо-учётка V1, gitleaks:allow

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Test
    void replayAndTaskSurviveApplicationRestart() throws Exception {
        String key = "restart-" + UUID.randomUUID();
        String taskId;
        String createdAt;

        try (ConfigurableApplicationContext first = start()) {
            HttpResponse<String> created = submit(port(first), key, "Пережить рестарт", "Описание");
            assertThat(created.statusCode()).isEqualTo(201);
            taskId = JsonPath.read(created.body(), "$.task.taskId");
            createdAt = JsonPath.read(created.body(), "$.task.createdAt");
        }
        String businessKey = scalar("select business_key::text from task where task_id = '" + taskId + "'");

        try (ConfigurableApplicationContext second = start()) {
            int port = port(second);
            HttpResponse<String> replay = submit(port, key, "Пережить рестарт", "Описание");
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
            assertThat(JsonPath.<String>read(replay.body(), "$.task.taskId")).isEqualTo(taskId);
            assertThat(JsonPath.<String>read(replay.body(), "$.task.createdAt")).isEqualTo(createdAt);

            HttpResponse<String> conflict = submit(port, key, "Другое содержимое", "Описание");
            assertThat(conflict.statusCode()).isEqualTo(409);
            assertThat(JsonPath.<String>read(conflict.body(), "$.code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");

            HttpResponse<String> detail = http.send(authorized(port, "/api/initiator/tasks/" + taskId).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(detail.statusCode()).isEqualTo(200);
            assertThat(JsonPath.<String>read(detail.body(), "$.status")).isEqualTo("PENDING_DELIVERY");
        }

        assertThat(scalar("select business_key::text from task where task_id = '" + taskId + "'"))
                .isEqualTo(businessKey);
        assertThat(scalar("select count(*) from task")).isEqualTo("1");
        assertThat(scalar("select count(*) from task_idempotency")).isEqualTo("1");
        assertThat(scalar("select count(*) from task_audit_event")).isEqualTo("1");
        assertThat(scalar("select count(*) from task_outbox where status = 'PENDING'")).isEqualTo("1");
        assertThat(scalar("select string_agg(version, ',' order by installed_rank) from flyway_schema_history"))
                .isEqualTo("1,2,3,4,5,6");
    }

    private static ConfigurableApplicationContext start() {
        // Аргументы командной строки имеют приоритет над application.yml (как переменные окружения в Compose).
        return new SpringApplicationBuilder(BackendApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--rte.security.demo-users.enabled=true",
                // R02-P2-001: посторонняя общая переменная LOG_FORMAT (значение, которое Spring Boot не знает)
                // больше не влияет на запуск — формат логов задаёт только RTE_LOG_FORMAT.
                "--LOG_FORMAT=json");
    }

    private static int port(ConfigurableApplicationContext context) {
        return Integer.parseInt(context.getEnvironment().getRequiredProperty("local.server.port"));
    }

    private HttpResponse<String> submit(int port, String key, String title, String description) throws Exception {
        HttpRequest request = authorized(port, "/api/initiator/tasks")
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"title\": \"" + title + "\", \"description\": \"" + description + "\"}"))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpRequest.Builder authorized(int port, String path) {
        String auth = Base64.getEncoder().encodeToString(
                (DEMO_INITIATOR + ":" + DEMO_INITIATOR_PASSWORD).getBytes(StandardCharsets.UTF_8));
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Basic " + auth);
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
