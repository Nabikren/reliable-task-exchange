package com.reliabletaskexchange.emulator.results;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.emulator.support.AbstractEmulatorIT;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.Response;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.TaskPayload;
import com.reliabletaskexchange.emulator.support.ResultReceiverStub.Received;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Result outbox и sender против настоящего локального HTTP-сервера; задержки — через управляемые часы. */
class ResultSenderIT extends AbstractEmulatorIT {

    @Autowired
    private ResultSender sender;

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
