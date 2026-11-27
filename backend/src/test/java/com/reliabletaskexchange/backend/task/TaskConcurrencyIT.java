package com.reliabletaskexchange.backend.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.backend.support.PostgresTestcontainersConfiguration;
import com.reliabletaskexchange.backend.support.TestAccounts;
import com.reliabletaskexchange.backend.support.TestAccounts.RowCounts;
import com.reliabletaskexchange.backend.user.Role;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Одновременные HTTP-запросы с одним Idempotency-Key через настоящий сервер и пул соединений.
 * Корректность обеспечивает ограничение PostgreSQL, а не синхронизация в JVM.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "rte.security.demo-users.enabled=true")
@Import(PostgresTestcontainersConfiguration.class)
class TaskConcurrencyIT {

    private static final int PARALLEL = 16;

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Test
    void concurrentIdenticalSubmitsCreateExactlyOneTask() throws Exception {
        TestAccounts accounts = new TestAccounts(jdbc, passwordEncoder);
        String initiator = accounts.create(Role.INITIATOR);
        String key = UUID.randomUUID().toString();

        List<HttpResponse<String>> responses = race(i -> submit(initiator, key, "Гонка", "Один submit"));

        List<Integer> statuses = responses.stream().map(HttpResponse::statusCode).toList();
        assertThat(statuses).containsOnly(200, 201);
        assertThat(statuses.stream().filter(s -> s == 201)).hasSize(1);
        List<String> taskIds = responses.stream().map(r -> JsonPath.<String>read(r.body(), "$.task.taskId")).toList();
        assertThat(taskIds).hasSize(PARALLEL).containsOnly(taskIds.getFirst());
        assertThat(responses.stream().filter(r -> r.statusCode() == 200))
                .allSatisfy(r -> assertThat(r.headers().firstValue("Idempotent-Replayed")).contains("true"));

        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
        assertThat(jdbc.queryForObject("select count(distinct business_key) from task where initiator_id = ?",
                Long.class, accounts.id(initiator))).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select count(*) from task_audit_event e join task t on t.task_id = e.task_id
                where t.initiator_id = ? and e.event_type = 'TASK_CREATED'""", Long.class, accounts.id(initiator)))
                .isEqualTo(1);
    }

    @Test
    void concurrentSubmitsWithSameKeyAndDifferentPayloadsYieldOneTaskAndConflicts() throws Exception {
        TestAccounts accounts = new TestAccounts(jdbc, passwordEncoder);
        String initiator = accounts.create(Role.INITIATOR);
        String key = UUID.randomUUID().toString();

        List<HttpResponse<String>> responses = race(i -> submit(initiator, key, "Вариант " + i, "D"));

        List<Integer> statuses = responses.stream().map(HttpResponse::statusCode).toList();
        assertThat(statuses.stream().filter(s -> s == 201)).hasSize(1);
        assertThat(statuses.stream().filter(s -> s == 409)).hasSize(PARALLEL - 1);
        assertThat(responses.stream().filter(r -> r.statusCode() == 409))
                .allSatisfy(r -> assertThat(JsonPath.<String>read(r.body(), "$.code"))
                        .isEqualTo("IDEMPOTENCY_KEY_REUSED"));
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
    }

    private List<HttpResponse<String>> race(IntFunction<Callable<HttpResponse<String>>> request) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < PARALLEL; i++) {
                Callable<HttpResponse<String>> call = request.apply(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    private Callable<HttpResponse<String>> submit(String username, String key, String title, String description) {
        String auth = Base64.getEncoder().encodeToString(
                (username + ":" + TestAccounts.PASSWORD).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/initiator/tasks"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Basic " + auth)
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"title\": \"" + title + "\", \"description\": \"" + description + "\"}"))
                .build();
        return () -> http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
