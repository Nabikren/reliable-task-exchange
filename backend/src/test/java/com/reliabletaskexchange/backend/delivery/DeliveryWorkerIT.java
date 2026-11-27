package com.reliabletaskexchange.backend.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.backend.delivery.DeliveryTransactions.Claim;
import com.reliabletaskexchange.backend.delivery.DeliveryTransactions.StaleLeaseException;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.support.ExternalServiceStub;
import com.reliabletaskexchange.backend.support.ExternalServiceStub.Behavior;
import com.reliabletaskexchange.backend.support.ExternalServiceStub.Received;
import com.reliabletaskexchange.backend.support.MutableClock;
import com.reliabletaskexchange.backend.support.PostgresTestcontainersConfiguration;
import com.reliabletaskexchange.backend.support.TestAccounts;
import com.reliabletaskexchange.backend.task.TaskInput;
import com.reliabletaskexchange.backend.task.TaskService;
import com.reliabletaskexchange.backend.user.Role;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Worker доставки на реальном PostgreSQL и настоящем локальном HTTP-сервере. Время двигается
 * {@link MutableClock}, jitter детерминирован (0 — полная экспоненциальная задержка), тик вызывается напрямую.
 */
@SpringBootTest(properties = {
        "rte.security.demo-users.enabled=true",
        "rte.test.suite=delivery-worker",
        "rte.delivery.enabled=false",
        "rte.delivery.connect-timeout=1s",
        "rte.delivery.request-timeout=500ms",
        "rte.delivery.lease-duration=30s",
        "rte.delivery.batch-size=10",
        "rte.delivery.worker-id=worker-main",
        "rte.delivery.backoff.base=1s",
        "rte.delivery.backoff.cap=60s",
        "rte.delivery.backoff.jitter-ratio=0.5"})
@Import({PostgresTestcontainersConfiguration.class, DeliveryWorkerIT.TestBeans.class})
class DeliveryWorkerIT {

    static final ExternalServiceStub STUB = new ExternalServiceStub();
    static final MutableClock CLOCK = new MutableClock(Instant.parse("2030-01-01T00:00:00Z"));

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

    @Autowired
    private DeliveryWorker worker;

    @Autowired
    private DeliveryTransactions transactions;

    @Autowired
    private ExternalTaskClient client;

    @Autowired
    private DeliveryProperties properties;

    @Autowired
    private TaskService taskService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private AuthenticatedUser initiator;

    @BeforeEach
    void isolate() {
        STUB.reset();
        CLOCK.advance(Duration.ofDays(1));
        // Записи предыдущих тестов не должны попадать в тик этого теста.
        jdbc.update("update task_delivery_attempt set outcome = 'ABANDONED_UNKNOWN', finished_at = started_at"
                + " where outcome = 'IN_PROGRESS'");
        jdbc.update("update task_outbox set status = 'PARKED', lease_token = null, locked_by = null,"
                + " locked_until = null where status in ('PENDING', 'IN_PROGRESS')");
        TestAccounts accounts = new TestAccounts(jdbc, passwordEncoder);
        String username = accounts.create(Role.INITIATOR);
        initiator = new AuthenticatedUser(accounts.id(username), username, Role.INITIATOR);
    }

    // 1, 2 -------------------------------------------------------------------------------------------------

    @Test
    void accepted202AcknowledgesWithOneAttemptAndCorrectPayload() {
        UUID taskId = createTask("Доставить", "Описание");

        DeliveryWorker.TickResult tick = worker.tick();

        assertThat(tick.delivered()).isEqualTo(1);
        List<Received> received = STUB.received();
        assertThat(received).hasSize(1);
        Received request = received.getFirst();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/external/tasks");
        assertThat(request.headers().keySet()).noneMatch(h -> h.equalsIgnoreCase("Authorization"));
        assertThat(request.json("$.schemaVersion")).isEqualTo("1");
        assertThat(request.json("$.taskId")).isEqualTo(taskId.toString());
        assertThat(request.json("$.businessKey")).isEqualTo(businessKey(taskId).toString());
        assertThat(request.json("$.title")).isEqualTo("Доставить");
        assertThat(request.json("$.description")).isEqualTo("Описание");

        List<Map<String, Object>> attempts = attempts(taskId);
        assertThat(attempts).hasSize(1);
        assertThat(attempts.getFirst()).containsEntry("attempt_id", UUID.fromString(request.json("$.attemptId")))
                .containsEntry("attempt_number", 1).containsEntry("outcome", "ACKNOWLEDGED")
                .containsEntry("trigger_type", "AUTOMATIC").containsEntry("http_status", 202)
                .containsEntry("worker_id", "worker-main");
        assertThat(attempts.getFirst().get("attempt_id")).isNotEqualTo(taskId).isNotEqualTo(businessKey(taskId));
        assertThat(outbox(taskId)).containsEntry("status", "ACKNOWLEDGED").containsEntry("lease_token", null)
                .containsEntry("attempt_count", 1);
        assertThat(taskStatus(taskId)).isEqualTo("DELIVERY_ACCEPTED");
        assertThat(auditTypes(taskId)).containsExactly("TASK_CREATED", "DELIVERY_ATTEMPT_STARTED",
                "DELIVERY_ACKNOWLEDGED");

        // Подтверждённая доставка никогда не переотправляется автоматически.
        CLOCK.advance(Duration.ofDays(30));
        worker.tick();
        assertThat(STUB.received()).hasSize(1);
        assertThat(attempts(taskId)).hasSize(1);
    }

    // 3, 10 ------------------------------------------------------------------------------------------------

    @Test
    void temporaryErrorsRetryWithoutLimitUsingNewAttemptIdsAndCappedBackoff() {
        UUID taskId = createTask("Повторы", "Временные ошибки");
        int failures = 12;
        for (int i = 0; i < failures; i++) {
            STUB.enqueue(Behavior.status(i % 3 == 0 ? 500 : i % 3 == 1 ? 429 : 503));
        }
        STUB.enqueue(Behavior.status(408), Behavior.status(425), Behavior.accept());

        List<Long> delaysSeconds = new ArrayList<>();
        int sent = 0;
        while (!"ACKNOWLEDGED".equals(outbox(taskId).get("status"))) {
            Instant before = CLOCK.instant();
            worker.tick();
            sent++;
            assertThat(STUB.received()).hasSize(sent);
            Map<String, Object> row = outbox(taskId);
            if ("PENDING".equals(row.get("status"))) {
                Instant next = ((java.sql.Timestamp) row.get("available_at")).toInstant();
                delaysSeconds.add(Duration.between(before, next).toSeconds());
                // До наступления available_at повторной отправки нет.
                worker.tick();
                assertThat(STUB.received()).hasSize(sent);
                CLOCK.set(next);
            }
            assertThat(sent).isLessThan(50);
        }

        assertThat(sent).isEqualTo(failures + 3);
        assertThat(delaysSeconds).startsWith(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L);
        assertThat(delaysSeconds).allMatch(d -> d <= 60);
        List<Received> received = STUB.received();
        Set<String> attemptIds = new HashSet<>();
        for (Received r : received) {
            attemptIds.add(r.json("$.attemptId"));
            assertThat(r.json("$.businessKey")).isEqualTo(businessKey(taskId).toString());
            assertThat(r.json("$.taskId")).isEqualTo(taskId.toString());
        }
        assertThat(attemptIds).hasSize(sent);
        List<Map<String, Object>> attempts = attempts(taskId);
        assertThat(attempts).hasSize(sent);
        assertThat(attempts).extracting(a -> a.get("attempt_number")).containsExactlyElementsOf(
                java.util.stream.IntStream.rangeClosed(1, sent).boxed().toList());
        assertThat(attempts.subList(0, sent - 1)).allMatch(a -> "RETRYABLE_ERROR".equals(a.get("outcome")));
        assertThat(attempts.getLast()).containsEntry("outcome", "ACKNOWLEDGED");
        assertThat(taskStatus(taskId)).isEqualTo("DELIVERY_ACCEPTED");
        assertThat(count("select count(*) from task_audit_event where task_id = ? and event_type = 'DELIVERY_RETRY_SCHEDULED'",
                taskId)).isEqualTo(sent - 1);
        assertThat(count("select count(*) from task_audit_event where task_id = ? and event_type = 'DELIVERY_PARKED'",
                taskId)).isZero();
    }

    @Test
    void connectFailureIsRetryable() throws Exception {
        UUID taskId = createTask("Нет соединения", "D");
        try (ExternalTaskClient offlineClient = new ExternalTaskClient(properties.withExternalBaseUrl(closedPortUrl()))) {
            new DeliveryWorker(transactions, offlineClient, "worker-offline", 10).tick();
        }

        // Отказ в соединении (на Windows может проявиться как таймаут connect): запрос точно не отправлен.
        assertThat(attempts(taskId)).singleElement().satisfies(a -> {
            assertThat(a).containsEntry("outcome", "RETRYABLE_ERROR").containsEntry("http_status", null);
            assertThat(a.get("error_code")).isIn("CONNECT_FAILED", "CONNECT_TIMEOUT");
        });
        assertThat(outbox(taskId)).containsEntry("status", "PENDING");
        assertThat(outbox(taskId).get("last_error_code")).isIn("CONNECT_FAILED", "CONNECT_TIMEOUT");
        assertThat(taskStatus(taskId)).isEqualTo("PENDING_DELIVERY");

        CLOCK.advance(Duration.ofSeconds(1));
        worker.tick();
        assertThat(outbox(taskId)).containsEntry("status", "ACKNOWLEDGED");
        assertThat(attempts(taskId)).extracting(a -> a.get("attempt_id")).doesNotHaveDuplicates().hasSize(2);
    }

    // 4 ----------------------------------------------------------------------------------------------------

    @Test
    void lostResponseAfterReceiptIsUnknownAndRetriedWithNewAttemptId() {
        UUID taskId = createTask("Потерянный ответ", "D");
        STUB.enqueue(Behavior.dropAfterReading(), Behavior.accept().delayed(1500), Behavior.accept());

        worker.tick();
        assertThat(attempts(taskId).getLast()).containsEntry("outcome", "UNKNOWN")
                .containsEntry("error_code", "CONNECTION_LOST");
        assertThat(outbox(taskId)).containsEntry("status", "PENDING");

        CLOCK.advance(Duration.ofSeconds(1));
        worker.tick(); // ответ задерживается дольше request-timeout
        assertThat(attempts(taskId).getLast()).containsEntry("outcome", "UNKNOWN")
                .containsEntry("error_code", "RESPONSE_TIMEOUT");

        CLOCK.advance(Duration.ofSeconds(2));
        worker.tick();
        assertThat(outbox(taskId)).containsEntry("status", "ACKNOWLEDGED");
        List<Received> received = STUB.received();
        assertThat(received).hasSize(3);
        assertThat(received).extracting(r -> r.json("$.businessKey")).containsOnly(businessKey(taskId).toString());
        assertThat(received).extracting(r -> r.json("$.attemptId")).doesNotHaveDuplicates();
        assertThat(auditTypes(taskId)).containsExactly("TASK_CREATED",
                "DELIVERY_ATTEMPT_STARTED", "DELIVERY_RETRY_SCHEDULED",
                "DELIVERY_ATTEMPT_STARTED", "DELIVERY_RETRY_SCHEDULED",
                "DELIVERY_ATTEMPT_STARTED", "DELIVERY_ACKNOWLEDGED");
    }

    // C03R1: 202 и заголовки сразу, тело не завершается ----------------------------------------------------

    @Test
    void stalledSuccessBodyIsBoundedUnknownAndRetriedWithNewAttemptId() {
        UUID taskId = createTask("Зависшее тело", "D");
        STUB.enqueue(Behavior.stallBodyAfterHeaders(202), Behavior.accept());

        DeliveryWorker.TickResult tick = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                client.exchangeDeadline().plusSeconds(3), () -> worker.tick());

        assertThat(tick.delivered()).isEqualTo(1);
        assertThat(attempts(taskId)).singleElement().satisfies(a -> assertThat(a)
                .containsEntry("outcome", "UNKNOWN").containsEntry("error_code", "RESPONSE_BODY_TIMEOUT")
                .containsEntry("http_status", 202));
        assertThat(outbox(taskId)).containsEntry("status", "PENDING").containsEntry("lease_token", null)
                .containsEntry("acknowledged_at", null).containsEntry("last_error_code", "RESPONSE_BODY_TIMEOUT");
        assertThat(taskStatus(taskId)).isEqualTo("PENDING_DELIVERY");
        assertThat(auditTypes(taskId)).endsWith("DELIVERY_RETRY_SCHEDULED").doesNotContain("DELIVERY_ACKNOWLEDGED");
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            while (STUB.activeExchanges() > 0) {
                Thread.sleep(10);
            }
        });

        CLOCK.advance(Duration.ofSeconds(1));
        worker.tick();
        assertThat(outbox(taskId)).containsEntry("status", "ACKNOWLEDGED");
        List<Received> received = STUB.received();
        assertThat(received).hasSize(2);
        assertThat(received.get(1).json("$.attemptId")).isNotEqualTo(received.get(0).json("$.attemptId"));
        assertThat(received.get(1).json("$.businessKey")).isEqualTo(received.get(0).json("$.businessKey"));
        assertThat(attempts(taskId)).extracting(a -> a.get("outcome")).containsExactly("UNKNOWN", "ACKNOWLEDGED");
    }

    // 5 ----------------------------------------------------------------------------------------------------

    @Test
    void permanentRejectionsParkAndAreNotRetriedAutomatically() {
        for (int status : new int[] {400, 409, 422}) {
            UUID taskId = createTask("Отказ " + status, "D");
            STUB.enqueue(Behavior.status(status));
            worker.tick();

            assertThat(outbox(taskId)).containsEntry("status", "PARKED")
                    .containsEntry("last_error_code", "HTTP_" + status).containsEntry("lease_token", null);
            assertThat(attempts(taskId)).singleElement().satisfies(a -> assertThat(a)
                    .containsEntry("outcome", "PERMANENT_ERROR").containsEntry("http_status", status));
            assertThat(taskStatus(taskId)).isEqualTo("DELIVERY_PROBLEM");
            // C05: запаркованная доставка открывает операционный инцидент.
            assertThat(auditTypes(taskId)).endsWith("DELIVERY_PARKED", "INCIDENT_OPENED");
        }
        int sent = STUB.received().size();
        CLOCK.advance(Duration.ofDays(365));
        worker.tick();
        worker.tick();
        assertThat(STUB.received()).hasSize(sent);
    }

    // 6 ----------------------------------------------------------------------------------------------------

    @Test
    void invalidSuccessResponsesNeverBecomeAcknowledged() {
        Map<String, Behavior> cases = new java.util.LinkedHashMap<>();
        cases.put("EMPTY_SUCCESS_BODY", Behavior.status(202, ""));
        cases.put("MALFORMED_SUCCESS_BODY", Behavior.status(202, "{not json"));
        cases.put("SUCCESS_NOT_ACCEPTED", Behavior.respond(202, r -> "{\"accepted\": false, \"businessKey\": \""
                + r.json("$.businessKey") + "\", \"attemptId\": \"" + r.json("$.attemptId") + "\"}"));
        cases.put("ATTEMPT_ID_MISMATCH", Behavior.respond(202, r -> "{\"accepted\": true, \"businessKey\": \""
                + r.json("$.businessKey") + "\", \"attemptId\": \"" + UUID.randomUUID() + "\"}"));
        cases.put("BUSINESS_KEY_MISMATCH", Behavior.respond(202, r -> "{\"accepted\": true, \"businessKey\": \""
                + UUID.randomUUID() + "\", \"attemptId\": \"" + r.json("$.attemptId") + "\"}"));
        // Корректное тело, но 200 вместо контрактного 202.
        cases.put("UNEXPECTED_STATUS", Behavior.respond(200, r -> "{\"accepted\": true, \"businessKey\": \""
                + r.json("$.businessKey") + "\", \"attemptId\": \"" + r.json("$.attemptId") + "\"}"));

        for (var entry : cases.entrySet()) {
            UUID taskId = createTask("Протокол " + entry.getKey(), "D");
            STUB.enqueue(entry.getValue());
            worker.tick();
            assertThat(outbox(taskId)).as(entry.getKey()).containsEntry("status", "PARKED")
                    .containsEntry("last_error_code", entry.getKey()).containsEntry("acknowledged_at", null);
            assertThat(attempts(taskId)).singleElement().satisfies(a -> assertThat(a)
                    .containsEntry("outcome", "PROTOCOL_ERROR").containsEntry("error_code", entry.getKey()));
            assertThat(taskStatus(taskId)).isEqualTo("DELIVERY_PROBLEM");
        }
        UUID notFound = createTask("Протокол 404", "D");
        STUB.enqueue(Behavior.status(404));
        worker.tick();
        assertThat(outbox(notFound)).containsEntry("status", "PARKED").containsEntry("last_error_code", "UNEXPECTED_STATUS");
        assertThat(count("select count(*) from task_audit_event e join task t on t.task_id = e.task_id"
                + " where t.initiator_id = ? and e.event_type = 'DELIVERY_ACKNOWLEDGED'", initiator.id())).isZero();
    }

    // 7 ----------------------------------------------------------------------------------------------------

    @Test
    void concurrentWorkersSendEachOutboxRowExactlyOnce() throws Exception {
        int tasks = 12;
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            ids.add(createTask("Гонка " + i, "D"));
        }
        STUB.setFallback(Behavior.accept().delayed(50));
        DeliveryWorker a = new DeliveryWorker(transactions, client, "worker-a", tasks);
        DeliveryWorker b = new DeliveryWorker(transactions, client, "worker-b", tasks);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Future<DeliveryWorker.TickResult> fa = pool.submit(() -> {
                start.await();
                return a.tick();
            });
            Future<DeliveryWorker.TickResult> fb = pool.submit(() -> {
                start.await();
                return b.tick();
            });
            start.countDown();
            int delivered = fa.get(60, TimeUnit.SECONDS).delivered() + fb.get(60, TimeUnit.SECONDS).delivered();
            assertThat(delivered).isEqualTo(tasks);
        } finally {
            pool.shutdownNow();
        }

        List<Received> received = STUB.received();
        assertThat(received).hasSize(tasks);
        assertThat(received).extracting(r -> r.json("$.taskId")).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(ids.stream().map(UUID::toString).toList());
        for (UUID id : ids) {
            assertThat(attempts(id)).singleElement().satisfies(x -> assertThat(x).containsEntry("outcome", "ACKNOWLEDGED"));
        }
        assertThat(count("select count(distinct worker_id) from task_delivery_attempt a join task t on t.task_id = a.task_id"
                + " where t.initiator_id = ?", initiator.id())).isBetween(1L, 2L);
    }

    // 8 ----------------------------------------------------------------------------------------------------

    @Test
    void expiredLeaseIsRecoveredAsUnknownAndRetriedWithNewAttemptId() {
        UUID taskId = createTask("Падение процесса", "D");
        // Процесс захватил запись и «упал» до (или после) HTTP-вызова: завершения не будет.
        Claim crashed = transactions.claimNext("worker-crashed").orElseThrow();
        assertThat(outbox(taskId)).containsEntry("status", "IN_PROGRESS").containsEntry("locked_by", "worker-crashed");

        CLOCK.advance(Duration.ofSeconds(29));
        worker.tick();
        assertThat(STUB.received()).isEmpty();
        assertThat(outbox(taskId)).containsEntry("status", "IN_PROGRESS");

        CLOCK.advance(Duration.ofSeconds(2));
        DeliveryWorker.TickResult tick = worker.tick();
        assertThat(tick.recovered()).isEqualTo(1);
        assertThat(STUB.received()).isEmpty(); // новая попытка — после backoff
        assertThat(attempts(taskId)).singleElement().satisfies(a -> assertThat(a)
                .containsEntry("attempt_id", crashed.attemptId()).containsEntry("outcome", "ABANDONED_UNKNOWN")
                .containsEntry("error_code", "LEASE_EXPIRED"));
        assertThat(outbox(taskId)).containsEntry("status", "PENDING").containsEntry("lease_token", null)
                .containsEntry("last_error_code", "LEASE_EXPIRED");
        assertThat(auditTypes(taskId)).endsWith("DELIVERY_LEASE_RECOVERED");

        CLOCK.advance(Duration.ofSeconds(1));
        worker.tick();
        assertThat(STUB.received()).singleElement().satisfies(r ->
                assertThat(r.json("$.attemptId")).isNotEqualTo(crashed.attemptId().toString()));
        List<Map<String, Object>> attempts = attempts(taskId);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(1)).containsEntry("attempt_number", 2).containsEntry("outcome", "ACKNOWLEDGED");
        assertThat(outbox(taskId)).containsEntry("status", "ACKNOWLEDGED");
    }

    // 9 ----------------------------------------------------------------------------------------------------

    @Test
    void staleCompletionCannotOverwriteNewLeaseOrTerminalState() {
        UUID taskId = createTask("Устаревший worker", "D");
        Claim stale = transactions.claimNext("worker-slow").orElseThrow();
        CLOCK.advance(Duration.ofSeconds(31));
        transactions.recoverExpiredLeases(10);
        CLOCK.advance(Duration.ofSeconds(1));
        Claim fresh = transactions.claimNext("worker-fresh").orElseThrow();
        assertThat(fresh.attemptId()).isNotEqualTo(stale.attemptId());

        // Медленный worker получил ответ поздно: его завершение не трогает новую lease.
        assertThatThrownBy(() -> transactions.complete(stale, DeliveryResult.of(AttemptOutcome.ACKNOWLEDGED, 202, null, null)))
                .isInstanceOf(StaleLeaseException.class);
        assertThat(outbox(taskId)).containsEntry("status", "IN_PROGRESS").containsEntry("lease_token", fresh.leaseToken())
                .containsEntry("locked_by", "worker-fresh");
        assertThat(taskStatus(taskId)).isEqualTo("PENDING_DELIVERY");

        transactions.complete(fresh, DeliveryResult.of(AttemptOutcome.PERMANENT_ERROR, 422, "HTTP_422", "rejected"));
        assertThatThrownBy(() -> transactions.complete(stale, DeliveryResult.of(AttemptOutcome.ACKNOWLEDGED, 202, null, null)))
                .isInstanceOf(StaleLeaseException.class);
        assertThatThrownBy(() -> transactions.complete(fresh, DeliveryResult.of(AttemptOutcome.ACKNOWLEDGED, 202, null, null)))
                .isInstanceOf(StaleLeaseException.class);

        assertThat(outbox(taskId)).containsEntry("status", "PARKED").containsEntry("acknowledged_at", null);
        assertThat(taskStatus(taskId)).isEqualTo("DELIVERY_PROBLEM");
        assertThat(attempts(taskId)).extracting(a -> a.get("outcome"))
                .containsExactly("ABANDONED_UNKNOWN", "PERMANENT_ERROR");
        assertThat(count("select count(*) from task_audit_event where task_id = ? and event_type = 'DELIVERY_ACKNOWLEDGED'",
                taskId)).isZero();
    }

    // 17 ---------------------------------------------------------------------------------------------------

    @Test
    void failedCompletionTransactionLeavesNoFalseAcknowledgement() {
        UUID taskId = createTask("ACK-FAIL probe", "D");
        jdbc.execute("""
                create or replace function rte_test_fail_ack() returns trigger language plpgsql as $$
                begin
                    if new.status = 'DELIVERY_ACCEPTED' and new.title like 'ACK-FAIL%' then
                        raise exception 'injected completion failure';
                    end if;
                    return new;
                end $$""");
        jdbc.execute("create trigger rte_test_fail_ack before update on task for each row"
                + " execute function rte_test_fail_ack()");
        try {
            DeliveryWorker.TickResult tick = worker.tick();
            assertThat(tick.failedCompletions()).isEqualTo(1);
            assertThat(STUB.received()).hasSize(1);
            assertThat(outbox(taskId)).containsEntry("status", "IN_PROGRESS").containsEntry("acknowledged_at", null);
            assertThat(attempts(taskId)).singleElement().satisfies(a -> assertThat(a).containsEntry("outcome", "IN_PROGRESS"));
            assertThat(taskStatus(taskId)).isEqualTo("PENDING_DELIVERY");
            assertThat(auditTypes(taskId)).doesNotContain("DELIVERY_ACKNOWLEDGED");
        } finally {
            jdbc.execute("drop trigger rte_test_fail_ack on task");
            jdbc.execute("drop function rte_test_fail_ack()");
        }

        CLOCK.advance(Duration.ofSeconds(31));
        worker.tick(); // восстановление lease
        CLOCK.advance(Duration.ofSeconds(1));
        worker.tick();
        assertThat(attempts(taskId)).extracting(a -> a.get("outcome")).containsExactly("ABANDONED_UNKNOWN", "ACKNOWLEDGED");
        assertThat(outbox(taskId)).containsEntry("status", "ACKNOWLEDGED");
        assertThat(STUB.received()).extracting(r -> r.json("$.attemptId")).doesNotHaveDuplicates().hasSize(2);
    }

    @Test
    void attemptRowsAreImmutableAfterCompletionInPostgres() {
        UUID taskId = createTask("Неизменность", "D");
        worker.tick();
        UUID attemptId = (UUID) attempts(taskId).getFirst().get("attempt_id");

        assertThatThrownBy(() -> jdbc.update("update task_delivery_attempt set outcome = 'UNKNOWN' where attempt_id = ?",
                attemptId)).hasMessageContaining("already finished");
        assertThatThrownBy(() -> jdbc.update("delete from task_delivery_attempt where attempt_id = ?", attemptId))
                .hasMessageContaining("cannot be removed");
        assertThatThrownBy(() -> jdbc.execute("truncate task_delivery_attempt")).hasMessageContaining("not allowed");

        UUID taskId2 = createTask("Неизменность-2", "D");
        Claim claim = transactions.claimNext("worker-x").orElseThrow();
        assertThat(claim.taskId()).isEqualTo(taskId2);
        assertThatThrownBy(() -> jdbc.update("update task_delivery_attempt set attempt_number = 7 where attempt_id = ?",
                claim.attemptId())).hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.update("update task_outbox set status = 'IN_PROGRESS', lease_token = null"
                + " where task_id = ?", taskId2)).hasMessageContaining("task_outbox_lease_check");
    }

    // --- helpers -------------------------------------------------------------------------------------------

    private UUID createTask(String title, String description) {
        return taskService.create(initiator, UUID.randomUUID().toString(), new TaskInput(title, description))
                .task().taskId();
    }

    private UUID businessKey(UUID taskId) {
        return jdbc.queryForObject("select business_key from task where task_id = ?", UUID.class, taskId);
    }

    private String taskStatus(UUID taskId) {
        return jdbc.queryForObject("select status from task where task_id = ?", String.class, taskId);
    }

    private Map<String, Object> outbox(UUID taskId) {
        return jdbc.queryForMap("select status, lease_token, locked_by, attempt_count, available_at, last_error_code,"
                + " acknowledged_at from task_outbox where task_id = ?", taskId);
    }

    private List<Map<String, Object>> attempts(UUID taskId) {
        return jdbc.queryForList("select attempt_id, attempt_number, trigger_type, outcome, worker_id, http_status,"
                + " error_code from task_delivery_attempt where task_id = ? order by attempt_number", taskId);
    }

    private List<String> auditTypes(UUID taskId) {
        return jdbc.queryForList("select event_type from task_audit_event where task_id = ? order by event_id",
                String.class, taskId);
    }

    private long count(String sql, Object arg) {
        return jdbc.queryForObject(sql, Long.class, arg);
    }

    private static URI closedPortUrl() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        return URI.create("http://127.0.0.1:" + port);
    }
}
