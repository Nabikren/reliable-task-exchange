package com.reliabletaskexchange.emulator.faults;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.reliabletaskexchange.emulator.support.AbstractEmulatorIT;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.Response;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.TaskPayload;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Control API и каждый delivery fault mode через настоящий HTTP. */
class FaultModesIT extends AbstractEmulatorIT {

    @Test
    void controlApiReadsReplacesAndResetsPlanAtomically() {
        Response initial = http.get("/api/control/fault-plan");
        assertThat(initial.<String>json("$.deliveryMode")).isEqualTo("NORMAL");
        long version = ((Number) initial.json("$.version")).longValue();

        Response replaced = http.put("/api/control/fault-plan", plan("TEMPORARY_ERROR", 3, "DELAYED", 2, 5000L, version));
        assertThat(replaced.status()).isEqualTo(200);
        assertThat(replaced.<String>json("$.deliveryMode")).isEqualTo("TEMPORARY_ERROR");
        assertThat(replaced.<Integer>json("$.deliveryRemaining")).isEqualTo(3);
        assertThat(replaced.<String>json("$.resultMode")).isEqualTo("DELAYED");
        assertThat(((Number) replaced.json("$.resultDelayMs")).longValue()).isEqualTo(5000);

        Response stale = http.put("/api/control/fault-plan", plan("NORMAL", 0, "NORMAL", 0, 0L, version));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.<String>json("$.code")).isEqualTo("FAULT_PLAN_VERSION_CONFLICT");
        assertThat(http.put("/api/control/fault-plan", plan("BROKEN", 1, "NORMAL", 0, 0L, null)).status()).isEqualTo(400);
        assertThat(http.put("/api/control/fault-plan", plan("NORMAL", 2, "NORMAL", 0, 0L, null)).status()).isEqualTo(400);
        assertThat(http.put("/api/control/fault-plan", plan("UNAVAILABLE", 0, "NORMAL", 0, 0L, null)).status())
                .isEqualTo(400);
        assertThat(http.put("/api/control/fault-plan", plan("UNAVAILABLE", 1001, "NORMAL", 0, 0L, null)).status())
                .isEqualTo(400);
        assertThat(http.put("/api/control/fault-plan", plan("NORMAL", 0, "DELAYED", 1, -1L, null)).status())
                .isEqualTo(400);
        assertThat(http.get("/api/control/fault-plan").<String>json("$.deliveryMode")).isEqualTo("TEMPORARY_ERROR");

        Response reset = http.post("/api/control/fault-plan/reset", "", Duration.ofSeconds(10));
        assertThat(reset.<String>json("$.deliveryMode")).isEqualTo("NORMAL");
        assertThat(reset.<String>json("$.resultMode")).isEqualTo("NORMAL");
        assertThat(jdbc.queryForObject("select delivery_mode from ext_fault_plan where id = 1", String.class))
                .isEqualTo("NORMAL");
    }

    @Test
    void preAcceptanceFaultsAreFiniteAndCreateNoOperation() {
        setPlan("UNAVAILABLE", 2);
        TaskPayload task = TaskPayload.random("Недоступность");
        Response first = http.submit(task);
        Response second = http.submit(task.withNewAttempt());
        assertThat(first.status()).isEqualTo(503);
        assertThat(first.<String>json("$.code")).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(second.status()).isEqualTo(503);
        assertThat(count("select count(*) from ext_operation where business_key = ?", task.businessKey())).isZero();
        assertThat(count("select count(*) from ext_delivery_attempt where business_key = ?", task.businessKey())).isZero();
        assertThat(http.get("/api/control/fault-plan").<String>json("$.deliveryMode")).isEqualTo("NORMAL");
        assertThat(http.submit(task.withNewAttempt()).status()).isEqualTo(202);

        setPlan("TEMPORARY_ERROR", 1);
        TaskPayload temp = TaskPayload.random("Временная ошибка");
        Response temporary = http.submit(temp);
        assertThat(temporary.status()).isEqualTo(503);
        assertThat(temporary.<String>json("$.code")).isEqualTo("TEMPORARY_ERROR");
        assertThat(http.submit(temp.withNewAttempt()).status()).isEqualTo(202);

        setPlan("CONTENT_REJECTED", 1);
        TaskPayload rejected = TaskPayload.random("Отказ");
        Response reject = http.submit(rejected);
        assertThat(reject.status()).isEqualTo(422);
        assertThat(reject.<String>json("$.code")).isEqualTo("CONTENT_REJECTED");
        assertThat(count("select count(*) from ext_operation where business_key = ?", rejected.businessKey())).isZero();

        assertThat(jdbc.queryForList("select outcome from ext_ingress_event where business_key in (?, ?, ?)"
                        + " and outcome like 'FAULT_%' order by event_id", String.class, task.businessKey(),
                temp.businessKey(), rejected.businessKey()))
                .containsExactly("FAULT_UNAVAILABLE", "FAULT_UNAVAILABLE", "FAULT_TEMPORARY_ERROR",
                        "FAULT_CONTENT_REJECTED");
    }

    @Test
    void invalidRequestsAndConflictsDoNotConsumeFaults() {
        TaskPayload accepted = TaskPayload.random("Принятое");
        http.submit(accepted);
        setPlan("TEMPORARY_ERROR", 1);

        assertThat(http.submit(accepted.withTitle(" ")).status()).isEqualTo(400);
        assertThat(http.get("/api/control/fault-plan").<Integer>json("$.deliveryRemaining")).isEqualTo(1);
        // Конфликт откатывает транзакцию приёма вместе с расходом fault.
        TaskPayload conflicting = accepted.withNewAttempt().withTitle("Конфликт");
        setPlan("LOSE_RESPONSE_AFTER_EXECUTION", 1);
        assertThat(http.submit(conflicting).status()).isEqualTo(409);
        assertThat(http.get("/api/control/fault-plan").<String>json("$.deliveryMode"))
                .isEqualTo("LOSE_RESPONSE_AFTER_EXECUTION");
    }

    @Test
    void parallelRequestsCannotBothSpendTheLastFault() throws Exception {
        setPlan("TEMPORARY_ERROR", 1);
        int parallel = 10;
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        List<Integer> statuses = new ArrayList<>();
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < parallel; i++) {
                TaskPayload task = TaskPayload.random("Последний fault " + i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return http.submit(task).status();
                }));
            }
            start.countDown();
            for (Future<Integer> f : futures) {
                statuses.add(f.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(statuses.stream().filter(s -> s == 503)).hasSize(1);
        assertThat(statuses.stream().filter(s -> s == 202)).hasSize(parallel - 1);
        assertThat(http.get("/api/control/fault-plan").<String>json("$.deliveryMode")).isEqualTo("NORMAL");
    }

    @Test
    void loseResponseAfterExecutionReallyExecutesThenWithholdsTheResponse() {
        setPlan("LOSE_RESPONSE_AFTER_EXECUTION", 1);
        TaskPayload first = TaskPayload.random("Потеря ответа");

        // Настоящий TCP-клиент: ответа нет, клиент получает таймаут (как backend C03).
        Exception noResponse = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> http.submitExpectingNoResponse(first, Duration.ofSeconds(1)));
        assertThat(noResponse).isInstanceOf(HttpTimeoutException.class);

        // Независимая проверка: операция уже фактически исполнена ровно один раз, до любого повтора.
        Response afterLoss = http.get("/api/diagnostics/operations/" + first.businessKey());
        assertThat(afterLoss.<String>json("$.operation.state")).isEqualTo("EXECUTED");
        assertThat(afterLoss.<Integer>json("$.operation.executionCount")).isEqualTo(1);
        assertThat(afterLoss.<String>json("$.attempts[0].responseDisposition")).isEqualTo("RESPONSE_LOST");

        // Повтор с новым attemptId и тем же businessKey: корректный ACK текущей попытки, исполнение не повторяется.
        TaskPayload retry = first.withNewAttempt();
        Response ack = http.submit(retry);
        assertThat(ack.status()).isEqualTo(202);
        assertThat(ack.<String>json("$.attemptId")).isEqualTo(retry.attemptId().toString());
        assertThat(ack.<String>json("$.businessKey")).isEqualTo(first.businessKey().toString());
        execution.executeNext();

        Response finalState = http.get("/api/diagnostics/operations/" + first.businessKey());
        assertThat(finalState.<Integer>json("$.operation.executionCount")).isEqualTo(1);
        assertThat(finalState.<List<String>>json("$.attempts[*].attemptId"))
                .containsExactly(first.attemptId().toString(), retry.attemptId().toString());
        assertThat(finalState.<List<String>>json("$.attempts[*].responseDisposition"))
                .containsExactly("RESPONSE_LOST", "ACK_SENT");
        assertThat(count("select count(*) from ext_execution where business_key = ?", first.businessKey())).isEqualTo(1);
        assertThat(http.get("/api/control/fault-plan").<String>json("$.deliveryMode")).isEqualTo("NORMAL");
    }

    @Test
    void backendLikeClientRecoversFromLostResponseWithoutSecondExecution() {
        // Повторяет семантику C03: таймаут -> UNKNOWN -> новый attemptId, тот же businessKey -> ACK.
        setPlan("LOSE_RESPONSE_AFTER_EXECUTION", 1);
        TaskPayload task = TaskPayload.random("Клиент как backend");
        List<UUID> attempts = new ArrayList<>();
        Response ack = null;
        for (int i = 0; i < 3 && ack == null; i++) {
            TaskPayload attempt = task.withAttempt(UUID.randomUUID());
            attempts.add(attempt.attemptId());
            try {
                Response r = http.post("/api/external/tasks", attempt.json(), Duration.ofSeconds(1));
                if (r.status() == 202) {
                    ack = r;
                }
            } catch (IllegalStateException timeout) {
                // UNKNOWN: ответ не получен
            }
        }
        assertThat(ack).isNotNull();
        assertThat(attempts).hasSize(2).doesNotHaveDuplicates();
        assertThat(ack.<String>json("$.attemptId")).isEqualTo(attempts.getLast().toString());
        assertThat(http.get("/api/diagnostics/operations/" + task.businessKey() + "/execution-count")
                .<Integer>json("$.executionCount")).isEqualTo(1);
    }

    private void setPlan(String mode, int remaining) {
        Response r = http.put("/api/control/fault-plan", plan(mode, remaining, "NORMAL", 0, 0L, null));
        assertThat(r.status()).isEqualTo(200);
    }

    static String plan(String delivery, int deliveryRemaining, String result, int resultRemaining, Long delay,
            Long expectedVersion) {
        return "{\"deliveryMode\": \"" + delivery + "\", \"deliveryRemaining\": " + deliveryRemaining
                + ", \"resultMode\": \"" + result + "\", \"resultRemaining\": " + resultRemaining
                + ", \"resultDelayMs\": " + delay
                + (expectedVersion == null ? "" : ", \"expectedVersion\": " + expectedVersion) + "}";
    }
}
