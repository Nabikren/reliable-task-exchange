package com.reliabletaskexchange.emulator.external;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.emulator.support.AbstractEmulatorIT;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.Response;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.TaskPayload;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Гонки приёма и исполнения разрешаются ограничениями и транзакциями PostgreSQL. */
class IngressConcurrencyIT extends AbstractEmulatorIT {

    private static final int PARALLEL = 16;

    @Autowired
    private DataSource dataSource;

    @Test
    void concurrentDifferentAttemptsOfOneBusinessKeyCreateOneOperation() throws Exception {
        TaskPayload base = TaskPayload.random("Гонка попыток");
        List<UUID> attempts = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) {
            attempts.add(UUID.randomUUID());
        }

        List<Response> responses = race(i -> () -> http.submit(base.withAttempt(attempts.get(i))));

        assertThat(responses).extracting(Response::status).containsOnly(202);
        for (int i = 0; i < PARALLEL; i++) {
            assertThat(responses.get(i).<String>json("$.attemptId")).isEqualTo(attempts.get(i).toString());
        }
        assertThat(count("select count(*) from ext_operation where business_key = ?", base.businessKey())).isEqualTo(1);
        assertThat(count("select count(*) from ext_delivery_attempt where business_key = ?", base.businessKey()))
                .isEqualTo(PARALLEL);
        assertThat(count("select count(*) from ext_ingress_event where business_key = ?"
                + " and outcome = 'ACCEPTED_NEW_OPERATION'", base.businessKey())).isEqualTo(1);
        execution.executeNext();
        assertThat(count("select count(*) from ext_execution where business_key = ?", base.businessKey())).isEqualTo(1);
    }

    @Test
    void concurrentSameAttemptIsStoredOnce() throws Exception {
        TaskPayload task = TaskPayload.random("Гонка одного attemptId");

        List<Response> responses = race(i -> () -> http.submit(task));

        assertThat(responses).extracting(Response::status).containsOnly(202);
        assertThat(count("select count(*) from ext_delivery_attempt where attempt_id = ?", task.attemptId())).isEqualTo(1);
        assertThat(count("select count(*) from ext_ingress_event where business_key = ? and outcome = 'REPLAYED_ATTEMPT'",
                task.businessKey())).isEqualTo(PARALLEL - 1);
    }

    @Test
    void concurrentExecutorsExecuteEachOperationExactlyOnce() throws Exception {
        List<UUID> keys = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            TaskPayload task = TaskPayload.random("Исполнение " + i);
            http.submit(task);
            keys.add(task.businessKey());
        }

        // Четыре исполнителя: фоновые executeNext и точечные executeIfAccepted (как в режиме потери ответа).
        List<Integer> executed = race(i -> () -> {
            int n = 0;
            if (i % 4 == 3) {
                for (UUID key : keys) {
                    n += execution.executeIfAccepted(key) ? 1 : 0;
                }
            } else {
                while (execution.executeNext().isPresent()) {
                    n++;
                }
            }
            return n;
        }, 4);

        assertThat(executed.stream().mapToInt(Integer::intValue).sum()).isEqualTo(keys.size());
        for (UUID key : keys) {
            assertThat(count("select count(*) from ext_execution where business_key = ?", key)).isEqualTo(1);
            assertThat(count("select count(*) from ext_result_message where business_key = ?", key)).isEqualTo(1);
        }
        assertThat(http.get("/api/diagnostics/summary").<Integer>json("$.maxExecutionsPerBusinessKey")).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("insert into ext_execution (business_key, executed_at, executed_by)"
                + " values (?, now(), 'second')", keys.getFirst())).hasMessageContaining("ext_execution_once_uk");
    }

    @Test
    void concurrentNewOperationRaceSpendsRejectingFaultExactlyOnce() throws Exception {
        long version = setPlan("CONTENT_REJECTED", 1);
        TaskPayload base = TaskPayload.random("Гонка новой операции под fault");

        List<Response> responses = race(i -> () -> http.submit(base.withAttempt(UUID.randomUUID())));

        assertThat(responses).extracting(Response::status).containsOnly(202, 422);
        assertThat(responses).filteredOn(r -> r.status() == 422).hasSize(1);
        assertThat(count("select count(*) from ext_operation where business_key = ?", base.businessKey())).isEqualTo(1);
        assertThat(count("select count(*) from ext_delivery_attempt where business_key = ?", base.businessKey()))
                .isEqualTo(PARALLEL - 1);
        assertPlan("NORMAL", 0, version + 1);
    }

    @Test
    void concurrentConflictingNewRequestsNeitherLoseNorMultiplyTheFault() throws Exception {
        long version = setPlan("UNAVAILABLE", 1);
        TaskPayload base = TaskPayload.random("Гонка конфликтующих taskId");
        TaskPayload other = base.withTaskId(UUID.randomUUID());

        List<TaskPayload> sent = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) {
            sent.add((i % 2 == 0 ? base : other).withAttempt(UUID.randomUUID()));
        }
        List<Response> responses = race(i -> () -> http.submit(sent.get(i)));

        // Fault достаётся ровно одному запросу; операцию создаёт один из двух taskId, второй получает 409.
        assertThat(responses).filteredOn(r -> r.status() == 503).hasSize(1);
        UUID winner = jdbc.queryForObject("select task_id from ext_operation where business_key = ?", UUID.class,
                base.businessKey());
        for (int i = 0; i < PARALLEL; i++) {
            int status = responses.get(i).status();
            if (status != 503) {
                assertThat(status).isEqualTo(sent.get(i).taskId().equals(winner) ? 202 : 409);
            }
        }
        assertThat(responses).filteredOn(r -> r.status() == 409)
                .allSatisfy(r -> assertThat(r.<String>json("$.code")).isEqualTo("BUSINESS_KEY_CONFLICT"));
        assertPlan("NORMAL", 0, version + 1);
    }

    @Test
    void conflictCreatedBetweenPrecheckAndFaultConsumptionRollsBackTheConsumption() throws Exception {
        long version = setPlan("TEMPORARY_ERROR", 1);
        TaskPayload request = TaskPayload.random("Конфликт появляется во время расхода");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = dataSource.getConnection()) {
            // Строка плана заблокирована: запрос пройдёт precheck и встанет на расходе fault.
            holder.setAutoCommit(false);
            holder.createStatement().execute("select 1 from ext_fault_plan where id = 1 for update");
            Future<Response> pending = pool.submit(() -> http.submit(request));
            awaitLockWaiter();
            // Конкурент тем временем фиксирует операцию с тем же businessKey и другим taskId.
            jdbc.update("""
                    insert into ext_operation (business_key, task_id, schema_version, title, description,
                                               payload_fingerprint, state, result_mode, result_delay_ms, accepted_at,
                                               updated_at)
                    values (?, ?, 1, 'Конкурент', 'Описание', repeat('b', 64), 'ACCEPTED', 'NORMAL', 0, now(), now())
                    """, request.businessKey(), UUID.randomUUID());
            holder.commit();

            Response response = pending.get(30, TimeUnit.SECONDS);
            assertThat(response.status()).isEqualTo(409);
            assertThat(response.<String>json("$.code")).isEqualTo("BUSINESS_KEY_CONFLICT");
        } finally {
            pool.shutdownNow();
        }
        // Расход fault откатился вместе с транзакцией приёма: последняя единица не потеряна.
        assertPlan("TEMPORARY_ERROR", 1, version);
        assertThat(count("select count(*) from ext_ingress_event where business_key = ? and outcome like 'FAULT_%'",
                request.businessKey())).isZero();
        TaskPayload fresh = TaskPayload.random("Следующий запрос получает fault");
        assertThat(http.submit(fresh).status()).isEqualTo(503);
        assertPlan("NORMAL", 0, version + 1);
    }

    private void awaitLockWaiter() throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Long waiting = jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database()"
                    + " and wait_event_type = 'Lock' and query like '%ext_fault_plan%'", Long.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("ingress transaction did not reach fault consumption");
    }

    private long setPlan(String mode, int remaining) {
        Response r = http.put("/api/control/fault-plan", "{\"deliveryMode\": \"" + mode + "\", \"deliveryRemaining\": "
                + remaining + ", \"resultMode\": \"NORMAL\", \"resultRemaining\": 0, \"resultDelayMs\": 0}");
        assertThat(r.status()).isEqualTo(200);
        return ((Number) r.json("$.version")).longValue();
    }

    private void assertPlan(String mode, int remaining, long version) {
        Response plan = http.get("/api/control/fault-plan");
        assertThat(plan.<String>json("$.deliveryMode")).isEqualTo(mode);
        assertThat(plan.<Integer>json("$.deliveryRemaining")).isEqualTo(remaining);
        assertThat(((Number) plan.json("$.version")).longValue()).isEqualTo(version);
    }

    private <T> List<T> race(IntFunction<Callable<T>> task) throws Exception {
        return race(task, PARALLEL);
    }

    private <T> List<T> race(IntFunction<Callable<T>> task, int parallel) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < parallel; i++) {
                Callable<T> call = task.apply(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
