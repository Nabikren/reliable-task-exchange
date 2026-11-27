package com.reliabletaskexchange.backend.support;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.reliabletaskexchange.backend.delivery.DeliveryRandom;
import com.reliabletaskexchange.backend.delivery.DeliveryWorker;
import com.reliabletaskexchange.backend.reconciliation.LocalSnapshotProbe;
import com.reliabletaskexchange.backend.result.ResultArrivalProbe;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.support.ExternalServiceStub.Behavior;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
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

/**
 * Общий контекст интеграционных тестов C05: реальный PostgreSQL, настоящий HTTP-сервер приложения на случайном
 * порту (callback шлётся сырыми байтами JDK HttpClient), заглушки внешнего сервиса доставки и diagnostics API,
 * worker вызывается явно, время — {@link MutableClock}. Один контекст на все наследники.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rte.security.demo-users.enabled=true",
        "rte.test.suite=c05-results",
        "rte.delivery.enabled=false",
        "rte.delivery.worker-id=worker-c05",
        "rte.delivery.backoff.base=1s",
        "rte.delivery.backoff.cap=60s",
        "rte.results.max-body-bytes=4096",
        "rte.results.stored-prefix-bytes=512",
        "rte.reconciliation.connect-timeout=500ms",
        "rte.reconciliation.request-timeout=700ms",
        "rte.reconciliation.max-response-bytes=8192"})
@AutoConfigureMockMvc
@Import({PostgresTestcontainersConfiguration.class, AbstractResultIT.TestBeans.class})
public abstract class AbstractResultIT {

    protected static final ExternalServiceStub EXTERNAL = new ExternalServiceStub();
    protected static final DiagnosticsStub DIAGNOSTICS = new DiagnosticsStub();
    protected static final MutableClock CLOCK = new MutableClock(Instant.parse("2033-01-01T00:00:00Z"));

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        MutableClock c05Clock() {
            return CLOCK;
        }

        @Bean
        @Primary
        DeliveryRandom c05NoJitter() {
            return () -> 0.0;
        }

        @Bean
        @Primary
        ResultArrivalProbe c05ArrivalProbe() {
            return seq -> ARRIVAL_PROBE.get().afterArrivalSeq(seq);
        }

        @Bean
        @Primary
        LocalSnapshotProbe c05SnapshotProbe() {
            return taskId -> SNAPSHOT_PROBE.get().afterFirstRead(taskId);
        }
    }

    /** Барьеры для детерминированных гонок (по умолчанию no-op; тесты возвращают их в исходное состояние). */
    protected static final AtomicReference<ResultArrivalProbe> ARRIVAL_PROBE =
            new AtomicReference<>(ResultArrivalProbe.NONE);
    protected static final AtomicReference<LocalSnapshotProbe> SNAPSHOT_PROBE =
            new AtomicReference<>(LocalSnapshotProbe.NONE);

    @DynamicPropertySource
    static void stubs(DynamicPropertyRegistry registry) {
        registry.add("rte.delivery.external-base-url", () -> EXTERNAL.baseUrl().toString());
        registry.add("rte.reconciliation.emulator-base-url", () -> DIAGNOSTICS.baseUrl().toString());
    }

    @Value("${local.server.port}")
    protected int port;

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected DeliveryWorker worker;

    @Autowired
    protected TaskService taskService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    protected final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    protected TestAccounts accounts;
    protected String initiatorName;
    protected AuthenticatedUser initiator;
    protected String operator;

    @BeforeEach
    void baseIsolate() {
        EXTERNAL.reset();
        DIAGNOSTICS.reset();
        ARRIVAL_PROBE.set(ResultArrivalProbe.NONE);
        SNAPSHOT_PROBE.set(LocalSnapshotProbe.NONE);
        CLOCK.advance(Duration.ofDays(1));
        // Записи предыдущих тестов не должны попадать в тик worker этого теста.
        jdbc.update("update task_delivery_attempt set outcome = 'ABANDONED_UNKNOWN', finished_at = started_at"
                + " where outcome = 'IN_PROGRESS'");
        jdbc.update("update task_outbox set status = 'PARKED', lease_token = null, locked_by = null,"
                + " locked_until = null where status in ('PENDING', 'IN_PROGRESS')");
        accounts = new TestAccounts(jdbc, passwordEncoder);
        initiatorName = accounts.create(Role.INITIATOR);
        initiator = new AuthenticatedUser(accounts.id(initiatorName), initiatorName, Role.INITIATOR);
        operator = accounts.create(Role.OPERATOR);
    }

    /** Новое задание инициатора; доставка остаётся в outbox до явного {@link #deliver}. */
    protected UUID createTask(AuthenticatedUser owner, String title) {
        return taskService.create(owner, "k-" + UUID.randomUUID(), new TaskInput(title, "Описание")).task().taskId();
    }

    protected UUID createTask(String title) {
        return createTask(initiator, title);
    }

    protected UUID businessKey(UUID taskId) {
        return jdbc.queryForObject("select business_key from task where task_id = ?", UUID.class, taskId);
    }

    /** Доставка задания с ответом внешнего сервиса {@code behavior}. */
    protected void deliver(UUID taskId, Behavior behavior) {
        EXTERNAL.enqueue(behavior);
        worker.tick();
    }

    protected void deliverAccepted(UUID taskId) {
        deliver(taskId, Behavior.accept());
    }

    /** Сообщение результата v1. */
    protected static String result(UUID messageId, UUID businessKey, String status, String createdAt, String details) {
        return "{\"schemaVersion\":1,\"messageId\":\"" + messageId + "\",\"businessKey\":\"" + businessKey
                + "\",\"resultStatus\":\"" + status + "\",\"externalCreatedAt\":\"" + createdAt
                + "\",\"details\":\"" + details + "\"}";
    }

    /** Callback сырыми байтами без пользовательской аутентификации. */
    protected HttpResponse<String> callback(String body) {
        return callback(body.getBytes(StandardCharsets.UTF_8));
    }

    protected HttpResponse<String> callback(byte[] body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/external/results"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    protected ResultActions getAs(String user, String path) throws Exception {
        return mvc.perform(get(path).with(httpBasic(user, TestAccounts.PASSWORD)));
    }

    protected ResultActions postAs(String user, String path, String key, String json) throws Exception {
        var request = post(path).with(httpBasic(user, TestAccounts.PASSWORD))
                .contentType(MediaType.APPLICATION_JSON).content(json == null ? "" : json);
        if (key != null) {
            request = request.header("Idempotency-Key", key);
        }
        return mvc.perform(request);
    }

    protected ResultActions resolve(String user, UUID taskId, String key, String reason) throws Exception {
        return postAs(user, "/api/operator/tasks/" + taskId + "/resolve-without-result", key,
                "{\"reason\":\"" + reason + "\"}");
    }

    protected List<String> auditTypes(UUID taskId) {
        return jdbc.queryForList("select event_type from task_audit_event where task_id = ? order by event_id",
                String.class, taskId);
    }

    protected long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
