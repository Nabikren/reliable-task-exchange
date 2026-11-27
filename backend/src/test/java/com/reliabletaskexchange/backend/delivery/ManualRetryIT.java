package com.reliabletaskexchange.backend.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.support.ExternalServiceStub;
import com.reliabletaskexchange.backend.support.ExternalServiceStub.Behavior;
import com.reliabletaskexchange.backend.support.MutableClock;
import com.reliabletaskexchange.backend.support.PostgresTestcontainersConfiguration;
import com.reliabletaskexchange.backend.support.TestAccounts;
import com.reliabletaskexchange.backend.task.TaskInput;
import com.reliabletaskexchange.backend.task.TaskService;
import com.reliabletaskexchange.backend.user.Role;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Ручной повтор оператора, история попыток и роли на реальном PostgreSQL и HTTP-сервере. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rte.security.demo-users.enabled=true",
        "rte.test.suite=manual-retry",
        "rte.delivery.enabled=false",
        "rte.delivery.worker-id=worker-manual",
        "rte.delivery.backoff.base=1s",
        "rte.delivery.backoff.cap=60s"})
@AutoConfigureMockMvc
@Import({PostgresTestcontainersConfiguration.class, ManualRetryIT.TestBeans.class})
class ManualRetryIT {

    static final ExternalServiceStub STUB = new ExternalServiceStub();
    static final MutableClock CLOCK = new MutableClock(Instant.parse("2031-01-01T00:00:00Z"));
    private static final String PROBLEM_JSON = "application/problem+json";

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        MutableClock testClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        DeliveryRandom noJitter() {
            return () -> 0.0;
        }
    }

    @DynamicPropertySource
    static void externalService(DynamicPropertyRegistry registry) {
        registry.add("rte.delivery.external-base-url", () -> STUB.baseUrl().toString());
    }

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private DeliveryWorker worker;

    @Autowired
    private DeliveryTransactions transactions;

    @Autowired
    private TaskService taskService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private TestAccounts accounts;
    private AuthenticatedUser initiator;
    private String initiatorName;
    private String operator;

    @BeforeEach
    void isolate() {
        STUB.reset();
        CLOCK.advance(Duration.ofDays(1));
        jdbc.update("update task_delivery_attempt set outcome = 'ABANDONED_UNKNOWN', finished_at = started_at"
                + " where outcome = 'IN_PROGRESS'");
        jdbc.update("update task_outbox set status = 'PARKED', lease_token = null, locked_by = null,"
                + " locked_until = null where status in ('PENDING', 'IN_PROGRESS')");
        accounts = new TestAccounts(jdbc, passwordEncoder);
        initiatorName = accounts.create(Role.INITIATOR);
        initiator = new AuthenticatedUser(accounts.id(initiatorName), initiatorName, Role.INITIATOR);
        operator = accounts.create(Role.OPERATOR);
    }

    // 12 ---------------------------------------------------------------------------------------------------

    @Test
    void manualRetryFromParkedSchedulesNewManualAttempt() throws Exception {
        UUID taskId = createTask("Парковка");
        STUB.enqueue(Behavior.status(422));
        worker.tick();
        assertThat(outboxStatus(taskId)).isEqualTo("PARKED");
        assertThat(taskStatus(taskId)).isEqualTo("DELIVERY_PROBLEM");

        retry(operator, taskId, "op-key-1", "  Партнёр исправил справочник  ")
                .andExpect(status().isAccepted())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.replayed").value(false))
                .andExpect(jsonPath("$.taskId").value(taskId.toString()))
                .andExpect(jsonPath("$.previousStatus").value("PARKED"))
                .andExpect(jsonPath("$.scheduledStatus").value("PENDING"));

        assertThat(outboxStatus(taskId)).isEqualTo("PENDING");
        assertThat(taskStatus(taskId)).isEqualTo("PENDING_DELIVERY");
        Map<String, Object> audit = jdbc.queryForMap("""
                select e.actor_role, u.username, e.details ->> 'reason' as reason,
                       e.details ->> 'previousStatus' as previous, e.details ->> 'actionKeyRef' as key_ref
                from task_audit_event e join demo_user u on u.id = e.actor_user_id
                where e.task_id = ? and e.event_type = 'MANUAL_RETRY_REQUESTED'""", taskId);
        assertThat(audit).containsEntry("actor_role", "OPERATOR").containsEntry("username", operator)
                .containsEntry("reason", "Партнёр исправил справочник").containsEntry("previous", "PARKED");
        assertThat(audit.get("key_ref")).isNotEqualTo("op-key-1");
        assertThat(STUB.received()).hasSize(1); // запрос оператора сам HTTP не выполняет

        worker.tick();
        List<Map<String, Object>> attempts = attempts(taskId);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(1)).containsEntry("trigger_type", "MANUAL").containsEntry("outcome", "ACKNOWLEDGED");
        assertThat(attempts.get(1).get("attempt_id")).isNotEqualTo(attempts.get(0).get("attempt_id"));
        assertThat(STUB.received().get(1).json("$.attemptId")).isEqualTo(attempts.get(1).get("attempt_id").toString());
        assertThat(STUB.received().get(1).json("$.businessKey")).isEqualTo(STUB.received().get(0).json("$.businessKey"));
        assertThat(taskStatus(taskId)).isEqualTo("DELIVERY_ACCEPTED");
    }

    @Test
    void manualRetryFromPendingMakesRecordAvailableImmediately() throws Exception {
        UUID taskId = createTask("Ожидание");
        STUB.enqueue(Behavior.status(503));
        worker.tick();
        assertThat(outboxStatus(taskId)).isEqualTo("PENDING");
        worker.tick();
        assertThat(STUB.received()).hasSize(1); // backoff ещё не истёк

        retry(operator, taskId, "op-pending", "Ускорить").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.previousStatus").value("PENDING"));
        worker.tick();

        assertThat(STUB.received()).hasSize(2);
        assertThat(attempts(taskId)).extracting(a -> a.get("trigger_type")).containsExactly("AUTOMATIC", "MANUAL");
        assertThat(outboxStatus(taskId)).isEqualTo("ACKNOWLEDGED");
    }

    // 13 ---------------------------------------------------------------------------------------------------

    @Test
    void manualRetryIsIdempotentPerOperatorKey() throws Exception {
        UUID taskId = parkedTask("Идемпотентность");
        UUID otherTask = parkedTask("Другое задание");

        retry(operator, taskId, "same-key", "Причина").andExpect(status().isAccepted());
        retry(operator, taskId, "same-key", " Причина ")
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.previousStatus").value("PARKED"));
        retry(operator, taskId, "same-key", "Другая причина")
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("OPERATOR_ACTION_KEY_REUSED"));
        retry(operator, otherTask, "same-key", "Причина")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPERATOR_ACTION_KEY_REUSED"));
        assertThat(outboxStatus(otherTask)).isEqualTo("PARKED");

        // Ключ создания задания и ключ операционного действия — разные области; другой оператор — свой ключ.
        String secondOperator = accounts.create(Role.OPERATOR);
        retry(secondOperator, otherTask, "same-key", "Причина").andExpect(status().isAccepted());

        assertThat(manualAudits(taskId)).isEqualTo(1);
        assertThat(manualAudits(otherTask)).isEqualTo(1);
        // Повтор после того, как worker уже доставил, по-прежнему возвращает сохранённый результат.
        worker.tick();
        assertThat(outboxStatus(taskId)).isEqualTo("ACKNOWLEDGED");
        retry(operator, taskId, "same-key", "Причина").andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));
        assertThat(manualAudits(taskId)).isEqualTo(1);
    }

    @Test
    void concurrentDoubleClickProducesSingleStateChange() throws Exception {
        UUID taskId = parkedTask("Двойной клик");
        int parallel = 10;
        HttpClient http = HttpClient.newHttpClient();
        String auth = Base64.getEncoder().encodeToString((operator + ":" + TestAccounts.PASSWORD)
                .getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/api/operator/tasks/" + taskId + "/retry"))
                .header("Authorization", "Basic " + auth)
                .header("Idempotency-Key", "double-click")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"reason\": \"Двойной клик\"}"))
                .build();

        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        List<Integer> statuses = new ArrayList<>();
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < parallel; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return http.send(request, HttpResponse.BodyHandlers.ofString());
                }));
            }
            start.countDown();
            for (var f : futures) {
                statuses.add(f.get(60, TimeUnit.SECONDS).statusCode());
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(statuses).containsOnly(200, 202);
        assertThat(statuses.stream().filter(s -> s == 202)).hasSize(1);
        assertThat(manualAudits(taskId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from task_operator_action where task_id = ?", Long.class, taskId))
                .isEqualTo(1);
        worker.tick();
        assertThat(attempts(taskId)).hasSize(2);
    }

    // 14 ---------------------------------------------------------------------------------------------------

    @Test
    void manualRetryIsRejectedForInProgressAndAcknowledged() throws Exception {
        UUID inProgress = createTask("В работе");
        transactions.claimNext("worker-busy").orElseThrow();
        retry(operator, inProgress, "busy-key", "Причина")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DELIVERY_IN_PROGRESS"));
        assertThat(outboxStatus(inProgress)).isEqualTo("IN_PROGRESS");
        assertThat(manualAudits(inProgress)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from task_operator_action where task_id = ?", Long.class,
                inProgress)).isZero();

        jdbc.update("update task_outbox set status = 'PARKED', lease_token = null, locked_by = null,"
                + " locked_until = null where task_id = ?", inProgress);
        jdbc.update("update task_delivery_attempt set outcome = 'ABANDONED_UNKNOWN', finished_at = started_at"
                + " where task_id = ? and outcome = 'IN_PROGRESS'", inProgress);
        UUID accepted = createTask("Принято");
        worker.tick();
        assertThat(outboxStatus(accepted)).isEqualTo("ACKNOWLEDGED");
        int sent = STUB.received().size();

        retry(operator, accepted, "acked-key", "Причина")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DELIVERY_ALREADY_ACCEPTED"));
        CLOCK.advance(Duration.ofDays(1));
        worker.tick();
        assertThat(STUB.received()).hasSize(sent);
        assertThat(outboxStatus(accepted)).isEqualTo("ACKNOWLEDGED");
        assertThat(manualAudits(accepted)).isZero();
        retry(operator, UUID.randomUUID(), "missing-key", "Причина")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
    }

    // 15 ---------------------------------------------------------------------------------------------------

    @Test
    void rolesAndValidationAreEnforced() throws Exception {
        UUID taskId = parkedTask("Роли");
        String path = "/api/operator/tasks/" + taskId;

        mvc.perform(post(path + "/retry").header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\": \"x\"}")).andExpect(status().isUnauthorized());
        mvc.perform(get(path + "/attempts")).andExpect(status().isUnauthorized());
        retry(initiatorName, taskId, "k", "x").andExpect(status().isForbidden());
        mvc.perform(get(path + "/attempts").with(httpBasic(initiatorName, TestAccounts.PASSWORD)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/initiator/tasks").with(httpBasic(operator, TestAccounts.PASSWORD))
                .header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\": \"t\", \"description\": \"d\"}")).andExpect(status().isForbidden());

        mvc.perform(post(path + "/retry").with(httpBasic(operator, TestAccounts.PASSWORD))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"))
                .andExpect(jsonPath("$.errors[0].code").value("REQUIRED"));
        retry(operator, taskId, "k", "   ").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("reason"))
                .andExpect(jsonPath("$.errors[0].code").value("BLANK"));
        retry(operator, taskId, "k", "я".repeat(501)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].code").value("TOO_LONG"));
        mvc.perform(post("/api/operator/tasks/not-a-uuid/retry").with(httpBasic(operator, TestAccounts.PASSWORD))
                        .header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("taskId"));
        retry(operator, taskId, "k", "я".repeat(500)).andExpect(status().isAccepted());
        assertThat(manualAudits(taskId)).isEqualTo(1);
    }

    // 16 ---------------------------------------------------------------------------------------------------

    @Test
    void attemptHistoryIsOrderedAndExposesOnlySafeFields() throws Exception {
        UUID taskId = createTask("История");
        STUB.enqueue(Behavior.status(500), Behavior.dropAfterReading(), Behavior.accept());
        worker.tick();
        CLOCK.advance(Duration.ofSeconds(1));
        worker.tick();
        CLOCK.advance(Duration.ofSeconds(2));
        worker.tick();

        String body = mvc.perform(get("/api/operator/tasks/" + taskId + "/attempts")
                        .with(httpBasic(operator, TestAccounts.PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskId").value(taskId.toString()))
                .andExpect(jsonPath("$.attempts.length()").value(3))
                .andExpect(jsonPath("$.attempts[0].attemptNumber").value(1))
                .andExpect(jsonPath("$.attempts[0].outcome").value("RETRYABLE_ERROR"))
                .andExpect(jsonPath("$.attempts[0].httpStatus").value(500))
                .andExpect(jsonPath("$.attempts[1].outcome").value("UNKNOWN"))
                .andExpect(jsonPath("$.attempts[2].outcome").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.attempts[2].trigger").value("AUTOMATIC"))
                .andReturn().getResponse().getContentAsString();

        List<Map<String, Object>> items = JsonPath.read(body, "$.attempts");
        assertThat(items).allSatisfy(item -> assertThat(item.keySet()).isSubsetOf(Set.of("attemptId", "attemptNumber",
                "trigger", "outcome", "workerId", "startedAt", "finishedAt", "httpStatus", "errorCode", "errorDetail")));
        List<String> leaseTokens = jdbc.queryForList("select lease_token::text from task_delivery_attempt where task_id = ?",
                String.class, taskId);
        assertThat(leaseTokens).noneMatch(body::contains);
        assertThat(body).doesNotContain("Authorization").doesNotContain("password").doesNotContain("Exception")
                .doesNotContain("\"title\"").doesNotContain("stub");
        assertThat(JsonPath.<String>read(body, "$.businessKey")).isEqualTo(
                jdbc.queryForObject("select business_key::text from task where task_id = ?", String.class, taskId));

        mvc.perform(get("/api/operator/tasks/" + taskId).with(httpBasic(operator, TestAccounts.PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task.status").value("DELIVERY_ACCEPTED"))
                .andExpect(jsonPath("$.delivery.status").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.delivery.attemptCount").value(3))
                .andExpect(jsonPath("$.delivery.acknowledgedAt").isNotEmpty())
                .andExpect(jsonPath("$.delivery.leaseToken").doesNotExist());
        mvc.perform(get("/api/initiator/tasks/" + taskId).with(httpBasic(initiatorName, TestAccounts.PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERY_ACCEPTED"))
                .andExpect(jsonPath("$.attempts").doesNotExist());
        mvc.perform(get("/api/operator/tasks/" + UUID.randomUUID() + "/attempts")
                        .with(httpBasic(operator, TestAccounts.PASSWORD)))
                .andExpect(status().isNotFound());
    }

    // --- helpers -------------------------------------------------------------------------------------------

    private ResultActions retry(String username, UUID taskId, String key, String reason) throws Exception {
        return mvc.perform(post("/api/operator/tasks/" + taskId + "/retry")
                .with(httpBasic(username, TestAccounts.PASSWORD))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\": \"" + reason + "\"}"));
    }

    private UUID createTask(String title) {
        return taskService.create(initiator, UUID.randomUUID().toString(), new TaskInput(title, "D")).task().taskId();
    }

    private UUID parkedTask(String title) {
        UUID taskId = createTask(title);
        STUB.enqueue(Behavior.status(400));
        worker.tick();
        assertThat(outboxStatus(taskId)).isEqualTo("PARKED");
        return taskId;
    }

    private String outboxStatus(UUID taskId) {
        return jdbc.queryForObject("select status from task_outbox where task_id = ?", String.class, taskId);
    }

    private String taskStatus(UUID taskId) {
        return jdbc.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private long manualAudits(UUID taskId) {
        return jdbc.queryForObject("select count(*) from task_audit_event where task_id = ?"
                + " and event_type = 'MANUAL_RETRY_REQUESTED'", Long.class, taskId);
    }

    private List<Map<String, Object>> attempts(UUID taskId) {
        return jdbc.queryForList("select attempt_id, trigger_type, outcome from task_delivery_attempt"
                + " where task_id = ? order by attempt_number", taskId);
    }
}
