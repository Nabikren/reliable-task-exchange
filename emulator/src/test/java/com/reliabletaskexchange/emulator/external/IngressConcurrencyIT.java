package com.reliabletaskexchange.emulator.external;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.emulator.support.AbstractEmulatorIT;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.Response;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.TaskPayload;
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
import org.junit.jupiter.api.Test;

/** Гонки приёма и исполнения разрешаются ограничениями и транзакциями PostgreSQL. */
class IngressConcurrencyIT extends AbstractEmulatorIT {

    private static final int PARALLEL = 16;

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
