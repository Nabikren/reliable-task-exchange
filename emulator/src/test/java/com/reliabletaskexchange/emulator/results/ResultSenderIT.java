package com.reliabletaskexchange.emulator.results;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.emulator.support.AbstractEmulatorIT;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.Response;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.TaskPayload;
import com.reliabletaskexchange.emulator.support.ResultReceiverStub;
import com.reliabletaskexchange.emulator.support.ResultReceiverStub.Received;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

/** Result outbox и sender против настоящего локального HTTP-сервера; задержки — через управляемые часы. */
class ResultSenderIT extends AbstractEmulatorIT {

    @Autowired
    private ResultSender sender;

    @Autowired
    private ResultDispatchTransactions transactions;

    @Test
    void normalModeSendsOneValidMessage() {
        UUID bk = acceptAndExecute("NORMAL", 0, 0);

        ResultSender.TickResult tick = sender.tick();

        assertThat(tick.delivered()).isEqualTo(1);
        List<Received> received = RECEIVER.received();
        assertThat(received).hasSize(1);
        Received message = received.getFirst();
        assertThat(message.path()).isEqualTo("/api/external/results");
        assertThat(JsonPath.<Integer>read(message.body(), "$.schemaVersion")).isEqualTo(1);
        assertThat(JsonPath.<String>read(message.body(), "$.businessKey")).isEqualTo(bk.toString());
        assertThat(JsonPath.<String>read(message.body(), "$.resultStatus")).isEqualTo("COMPLETED");
        assertThat(JsonPath.<String>read(message.body(), "$.details")).startsWith("Executed: ");
        String messageId = JsonPath.read(message.body(), "$.messageId");
        assertThat(messageId).isEqualTo(scalar("select message_id::text from ext_result_message where business_key = ?",
                bk));
        assertThat(Instant.parse(JsonPath.read(message.body(), "$.externalCreatedAt"))).isNotNull();
        assertThat(message.body()).doesNotContain("attemptId");
        Response detail = http.get("/api/diagnostics/operations/" + bk);
        assertThat(detail.<String>json("$.dispatches[0].state")).isEqualTo("DELIVERED");
        assertThat(detail.<String>json("$.dispatches[0].sendAttempts[0].outcome")).isEqualTo("DELIVERED");
        assertThat(detail.<Integer>json("$.dispatches[0].sendAttempts[0].httpStatus")).isEqualTo(202);
        assertThat(sender.tick().delivered()).isZero();
    }

    @Test
    void delayedModeWaitsForDueTimeWithoutSleeping() {
        UUID bk = acceptAndExecute("DELAYED", 1, 60_000);

        assertThat(sender.tick().delivered()).isZero();
        CLOCK.advance(Duration.ofSeconds(59));
        assertThat(sender.tick().delivered()).isZero();
        CLOCK.advance(Duration.ofSeconds(2));
        assertThat(sender.tick().delivered()).isEqualTo(1);
        assertThat(RECEIVER.received()).singleElement()
                .satisfies(r -> assertThat(JsonPath.<String>read(r.body(), "$.businessKey")).isEqualTo(bk.toString()));
    }

    @Test
    void duplicateModeSendsSameMessageIdTwice() {
        UUID bk = acceptAndExecute("DUPLICATE", 1, 0);

        sender.tick();

        List<Received> received = RECEIVER.received();
        assertThat(received).hasSize(2);
        assertThat(received).extracting(r -> JsonPath.<String>read(r.body(), "$.messageId")).containsOnly(
                scalar("select message_id::text from ext_result_message where business_key = ?", bk));
        assertThat(received.get(0).body()).isEqualTo(received.get(1).body());
        assertThat(count("select count(*) from ext_result_message where business_key = ?", bk)).isEqualTo(1);
    }

    @Test
    void oldAfterNewDeliversNewerMessageFirst() {
        acceptAndExecute("OLD_AFTER_NEW", 1, 0);

        sender.tick();

        List<Received> received = RECEIVER.received();
        assertThat(received).hasSize(2);
        Instant firstCreated = Instant.parse(JsonPath.read(received.get(0).body(), "$.externalCreatedAt"));
        Instant secondCreated = Instant.parse(JsonPath.read(received.get(1).body(), "$.externalCreatedAt"));
        assertThat(secondCreated).isBefore(firstCreated);
        assertThat(JsonPath.<String>read(received.get(0).body(), "$.resultStatus")).isEqualTo("COMPLETED");
        assertThat(JsonPath.<String>read(received.get(1).body(), "$.resultStatus")).isEqualTo("STARTED");
        assertThat(JsonPath.<String>read(received.get(0).body(), "$.messageId"))
                .isNotEqualTo(JsonPath.<String>read(received.get(1).body(), "$.messageId"));
    }

    @Test
    void malformedModeSendsUnparseableBody() {
        UUID bk = acceptAndExecute("MALFORMED", 1, 0);

        sender.tick();

        Received received = RECEIVER.received().getFirst();
        assertThat(received.body()).contains(bk.toString()).hasSizeLessThan(200);
        assertThatThrownBy(() -> JsonPath.parse(received.body()).read("$.resultStatus")).isInstanceOf(Exception.class);
        assertThat(count("select count(*) from ext_result_message where business_key = ? and malformed", bk))
                .isEqualTo(1);
    }

    @Test
    void resultPlanIsFixedAtAcceptance() {
        put("DUPLICATE", 1, 0);
        TaskPayload task = TaskPayload.random("План фиксируется при принятии");
        http.submit(task);
        http.post("/api/control/fault-plan/reset", "", Duration.ofSeconds(10));
        put("MALFORMED", 5, 0);
        execution.executeNext();

        sender.tick();

        assertThat(RECEIVER.received()).hasSize(2)
                .allSatisfy(r -> assertThat(JsonPath.<String>read(r.body(), "$.resultStatus")).isEqualTo("COMPLETED"));
        assertThat(http.get("/api/diagnostics/operations/" + task.businessKey()).<String>json("$.operation.resultMode"))
                .isEqualTo("DUPLICATE");
    }

    @Test
    void failedSendIsRetriedAndLaterDispatchWaitsForEarlierOne() {
        UUID bk = acceptAndExecute("DUPLICATE", 1, 0);
        RECEIVER.enqueue(503);

        ResultSender.TickResult first = sender.tick();

        assertThat(first.failed()).isEqualTo(1);
        assertThat(first.delivered()).isZero(); // вторая отправка ждёт доставки первой
        assertThat(RECEIVER.received()).hasSize(1);
        Response detail = http.get("/api/diagnostics/operations/" + bk);
        assertThat(detail.<String>json("$.dispatches[0].state")).isEqualTo("PENDING");
        assertThat(detail.<String>json("$.dispatches[0].lastErrorCode")).isEqualTo("HTTP_503");
        assertThat(detail.<String>json("$.dispatches[0].sendAttempts[0].outcome")).isEqualTo("FAILED");

        assertThat(sender.tick().delivered()).isZero();
        CLOCK.advance(Duration.ofSeconds(1));
        assertThat(sender.tick().delivered()).isEqualTo(2);
        assertThat(RECEIVER.received()).hasSize(3);
        Response done = http.get("/api/diagnostics/operations/" + bk);
        assertThat(done.<List<String>>json("$.dispatches[*].state")).containsExactly("DELIVERED", "DELIVERED");
        assertThat(done.<Integer>json("$.dispatches[0].attemptCount")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 409, 422, 302, 410})
    void permanentStatusParksDispatchAfterOneAttempt(int status) {
        UUID bk = acceptAndExecute("NORMAL", 0, 0);
        RECEIVER.enqueue(status);

        ResultSender.TickResult tick = sender.tick();

        assertThat(tick.parked()).isEqualTo(1);
        assertThat(tick.failed()).isZero();
        Response detail = http.get("/api/diagnostics/operations/" + bk);
        assertThat(detail.<String>json("$.dispatches[0].state")).isEqualTo("PARKED");
        assertThat(detail.<String>json("$.dispatches[0].lastErrorCode")).isEqualTo("HTTP_" + status);
        assertThat(detail.<String>json("$.dispatches[0].parkedAt")).isNotNull();
        assertThat(detail.<String>json("$.dispatches[0].deliveredAt")).isNull();
        assertThat(detail.<String>json("$.dispatches[0].sendAttempts[0].outcome")).isEqualTo("REJECTED");
        assertThat(detail.<Integer>json("$.dispatches[0].sendAttempts[0].httpStatus")).isEqualTo(status);

        // Ни следующий тик, ни истечение любого backoff, ни восстановление lease не отправляют её снова.
        CLOCK.advance(Duration.ofHours(1));
        assertThat(sender.tick()).isEqualTo(new ResultSender.TickResult(0, 0, 0, 0, 0));
        assertThat(RECEIVER.received()).hasSize(1);
        assertThat(count("select count(*) from ext_result_send_attempt a join ext_result_dispatch d"
                + " on d.dispatch_id = a.dispatch_id where d.business_key = ?", bk)).isEqualTo(1);
        assertThat(((Number) http.get("/api/diagnostics/summary").json("$.parkedDispatches")).longValue())
                .isPositive();
    }

    @Test
    void malformedResultRejectedByReceiverIsSentOnceAndStaysParked() {
        UUID bk = acceptAndExecute("MALFORMED", 1, 0);
        RECEIVER.enqueue(400);

        sender.tick();
        for (int i = 0; i < 5; i++) {
            CLOCK.advance(Duration.ofMinutes(5));
            sender.tick();
        }

        assertThat(RECEIVER.received()).hasSize(1);
        Response detail = http.get("/api/diagnostics/operations/" + bk);
        assertThat(detail.<String>json("$.dispatches[0].state")).isEqualTo("PARKED");
        assertThat(detail.<String>json("$.dispatches[0].lastErrorCode")).isEqualTo("HTTP_400");
        assertThat(detail.<Integer>json("$.dispatches[0].attemptCount")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 425, 429, 500, 503})
    void retryableStatusReturnsDispatchToPendingAndIsRetried(int status) {
        UUID bk = acceptAndExecute("NORMAL", 0, 0);
        RECEIVER.enqueue(status);

        ResultSender.TickResult first = sender.tick();

        assertThat(first.failed()).isEqualTo(1);
        assertThat(first.parked()).isZero();
        Response detail = http.get("/api/diagnostics/operations/" + bk);
        assertThat(detail.<String>json("$.dispatches[0].state")).isEqualTo("PENDING");
        assertThat(detail.<String>json("$.dispatches[0].lastErrorCode")).isEqualTo("HTTP_" + status);
        assertThat(detail.<String>json("$.dispatches[0].sendAttempts[0].outcome")).isEqualTo("FAILED");
        CLOCK.advance(Duration.ofSeconds(1));
        assertThat(sender.tick().delivered()).isEqualTo(1);
        assertThat(http.get("/api/diagnostics/operations/" + bk).<String>json("$.dispatches[0].state"))
                .isEqualTo("DELIVERED");
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 201, 204})
    void any2xxIsDelivered(int status) {
        UUID bk = acceptAndExecute("NORMAL", 0, 0);
        RECEIVER.enqueue(status);

        assertThat(sender.tick().delivered()).isEqualTo(1);
        assertThat(http.get("/api/diagnostics/operations/" + bk).<String>json("$.dispatches[0].state"))
                .isEqualTo("DELIVERED");
    }

    @Test
    void transportFailuresAreRetriedWithPreciseCodesAndReleaseTheLease() {
        UUID bk = acceptAndExecute("NORMAL", 0, 0);
        RECEIVER.enqueue(ResultReceiverStub.HANG);

        long started = System.nanoTime();
        assertThat(sender.tick().failed()).isEqualTo(1);
        // request-timeout 1s, общий deadline 2s: ответ не пришёл — RESPONSE_TIMEOUT в пределах deadline.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2_900));
        Response afterHang = http.get("/api/diagnostics/operations/" + bk);
        assertThat(afterHang.<String>json("$.dispatches[0].state")).isEqualTo("PENDING");
        assertThat(afterHang.<String>json("$.dispatches[0].lastErrorCode")).isEqualTo("RESPONSE_TIMEOUT");
        assertThat(afterHang.<String>json("$.dispatches[0].sendAttempts[0].errorCode")).isEqualTo("RESPONSE_TIMEOUT");

        RECEIVER.enqueue(ResultReceiverStub.CLOSE);
        CLOCK.advance(Duration.ofSeconds(1));
        assertThat(sender.tick().failed()).isEqualTo(1);
        assertThat(http.get("/api/diagnostics/operations/" + bk).<String>json("$.dispatches[0].lastErrorCode"))
                .isEqualTo("CONNECTION_FAILED");

        CLOCK.advance(Duration.ofSeconds(2));
        assertThat(sender.tick().delivered()).isEqualTo(1);
        Response done = http.get("/api/diagnostics/operations/" + bk);
        assertThat(done.<String>json("$.dispatches[0].state")).isEqualTo("DELIVERED");
        assertThat(done.<List<String>>json("$.dispatches[0].sendAttempts[*].outcome"))
                .containsExactly("FAILED", "FAILED", "DELIVERED");
        assertThat(count("select count(*) from ext_result_dispatch where state = 'IN_PROGRESS'")).isZero();
        assertThat(count("select count(*) from ext_result_send_attempt where outcome = 'IN_PROGRESS'")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DUPLICATE", "OLD_AFTER_NEW"})
    void parkedEarlierDispatchBlocksTheRestOfTheChain(String mode) {
        UUID bk = acceptAndExecute(mode, 1, 0);
        RECEIVER.enqueue(422);

        sender.tick();
        for (int i = 0; i < 3; i++) {
            CLOCK.advance(Duration.ofMinutes(10));
            sender.tick();
        }

        // Выбранная семантика: порядок важнее «хвоста» — следующая отправка не обгоняет припаркованную.
        assertThat(RECEIVER.received()).hasSize(1);
        Response detail = http.get("/api/diagnostics/operations/" + bk);
        assertThat(detail.<List<String>>json("$.dispatches[*].state")).containsExactly("PARKED", "PENDING");
        assertThat(detail.<Integer>json("$.dispatches[1].attemptCount")).isZero();
    }

    @Test
    void staleLeaseCannotParkOrOverwriteANewerAttempt() {
        UUID bk = acceptAndExecute("NORMAL", 0, 0);
        ResultDispatchTransactions.Claim stale = transactions.claimNext().orElseThrow();
        CLOCK.advance(Duration.ofSeconds(31));
        assertThat(transactions.recoverExpired(10)).isEqualTo(1);
        CLOCK.advance(Duration.ofSeconds(2));
        ResultDispatchTransactions.Claim fresh = transactions.claimNext().orElseThrow();

        assertThat(transactions.complete(stale, new ResultHttpClient.SendResult(
                ResultHttpClient.Disposition.PERMANENT, 400, "HTTP_400"))).isFalse();
        Response during = http.get("/api/diagnostics/operations/" + bk);
        assertThat(during.<String>json("$.dispatches[0].state")).isEqualTo("IN_PROGRESS");
        assertThat(during.<List<String>>json("$.dispatches[0].sendAttempts[*].outcome"))
                .containsExactly("ABANDONED", "IN_PROGRESS");

        assertThat(transactions.complete(fresh, new ResultHttpClient.SendResult(
                ResultHttpClient.Disposition.DELIVERED, 202, null))).isTrue();
        assertThat(http.get("/api/diagnostics/operations/" + bk).<String>json("$.dispatches[0].state"))
                .isEqualTo("DELIVERED");
    }

    @Test
    void databaseRejectsInconsistentParkedState() {
        UUID bk = acceptAndExecute("NORMAL", 0, 0);
        RECEIVER.enqueue(404);
        sender.tick();

        assertThatThrownBy(() -> jdbc.update("update ext_result_dispatch set parked_at = null where business_key = ?",
                bk)).hasMessageContaining("ext_result_dispatch_parked_check");
        assertThatThrownBy(() -> jdbc.update("update ext_result_dispatch set last_error_code = null"
                + " where business_key = ?", bk)).hasMessageContaining("ext_result_dispatch_parked_check");
        assertThatThrownBy(() -> jdbc.update("update ext_result_dispatch set delivered_at = now()"
                + " where business_key = ?", bk)).hasMessageContaining("ext_result_dispatch_delivered_check");
        assertThatThrownBy(() -> jdbc.update("update ext_result_send_attempt set outcome = 'DELIVERED'"
                + " where dispatch_id = (select dispatch_id from ext_result_dispatch where business_key = ?)", bk))
                .hasMessageContaining("single completion");
    }

    private UUID acceptAndExecute(String resultMode, int remaining, long delayMs) {
        put(resultMode, remaining, delayMs);
        TaskPayload task = TaskPayload.random("Результат " + resultMode);
        assertThat(http.submit(task).status()).isEqualTo(202);
        assertThat(execution.executeNext()).contains(task.businessKey());
        return task.businessKey();
    }

    private void put(String resultMode, int remaining, long delayMs) {
        Response r = http.put("/api/control/fault-plan", "{\"deliveryMode\": \"NORMAL\", \"deliveryRemaining\": 0,"
                + " \"resultMode\": \"" + resultMode + "\", \"resultRemaining\": " + remaining
                + ", \"resultDelayMs\": " + delayMs + "}");
        assertThat(r.status()).isEqualTo(200);
    }

    private String scalar(String sql, Object arg) {
        return jdbc.queryForObject(sql, String.class, arg);
    }
}
