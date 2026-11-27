package com.reliabletaskexchange.backend.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.reliabletaskexchange.backend.support.ExternalServiceStub;
import com.reliabletaskexchange.backend.support.ExternalServiceStub.Behavior;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Клиент контракта v1 против настоящего локального HTTP-сервера. Главное (C03R1): весь обмен, включая тело
 * ответа, ограничен {@link ExternalTaskClient#exchangeDeadline()}, зависший обмен отменяется, тело не читается
 * сверх предела. Таймауты короткие, реальных многосекундных ожиданий нет.
 */
class ExternalTaskClientTest {

    private static final ExternalServiceStub STUB = new ExternalServiceStub();
    private static final Duration CONNECT = Duration.ofMillis(700);
    private static final Duration REQUEST = Duration.ofMillis(300);
    /** Строгий верхний предел одного вызова в тесте: deadline (1 с) + запас на планирование потоков. */
    private static final Duration HARD_LIMIT = Duration.ofSeconds(3);

    private ExternalTaskClient client;

    @BeforeEach
    void setUp() {
        STUB.reset();
        client = new ExternalTaskClient(properties(STUB.baseUrl()));
    }

    @AfterEach
    void tearDown() {
        client.close();
    }

    @AfterAll
    static void stop() {
        STUB.close();
    }

    @Test
    void stalledBodyAfter202IsBoundedAndUnknown() {
        STUB.enqueue(Behavior.stallBodyAfterHeaders(202));
        long start = System.nanoTime();

        DeliveryResult result = assertTimeoutPreemptively(HARD_LIMIT, () -> client.deliver(request()));

        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
        assertThat(result.outcome()).isEqualTo(AttemptOutcome.UNKNOWN);
        assertThat(result.errorCode()).isEqualTo("RESPONSE_BODY_TIMEOUT");
        assertThat(result.httpStatus()).isEqualTo(202);
        assertThat(elapsed).isLessThan(client.exchangeDeadline().plusMillis(700));
        assertThat(elapsed).isGreaterThanOrEqualTo(client.exchangeDeadline().minusMillis(50));
        awaitServerReleased();
        assertThat(STUB.lastStreamedBytes()).isLessThan(1_000); // тело действительно не было завершено
    }

    @Test
    void endlessChunkedSuccessBodyIsCutAtTheLimitWithoutUnboundedRead() {
        STUB.enqueue(Behavior.endlessBody());

        DeliveryResult result = assertTimeoutPreemptively(HARD_LIMIT, () -> client.deliver(request()));

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.PROTOCOL_ERROR);
        assertThat(result.errorCode()).isEqualTo("SUCCESS_BODY_TOO_LARGE");
        assertThat(result.httpStatus()).isEqualTo(202);
        awaitServerReleased();
        // Сервер успел записать только то, что поместилось в буферы сокетов до закрытия клиентом.
        assertThat(STUB.lastStreamedBytes()).isLessThan(32L * 1024 * 1024);
    }

    @Test
    void stalledBodyOfNonSuccessStatusDoesNotDelayClassification() {
        STUB.enqueue(Behavior.stallBodyAfterHeaders(503));
        long start = System.nanoTime();

        DeliveryResult result = assertTimeoutPreemptively(HARD_LIMIT, () -> client.deliver(request()));

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_ERROR);
        assertThat(result.errorCode()).isEqualTo("HTTP_503");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(client.exchangeDeadline());
        awaitServerReleased();
    }

    @Test
    void existingClassificationIsPreserved() {
        STUB.enqueue(Behavior.accept().delayed(1_500));
        DeliveryResult headerTimeout = assertTimeoutPreemptively(HARD_LIMIT, () -> client.deliver(request()));
        assertThat(headerTimeout.outcome()).isEqualTo(AttemptOutcome.UNKNOWN);
        assertThat(headerTimeout.errorCode()).isEqualTo("RESPONSE_TIMEOUT");
        assertThat(headerTimeout.httpStatus()).isNull();

        STUB.enqueue(Behavior.dropAfterReading());
        assertThat(client.deliver(request())).extracting(DeliveryResult::outcome, DeliveryResult::errorCode)
                .containsExactly(AttemptOutcome.UNKNOWN, "CONNECTION_LOST");

        STUB.enqueue(Behavior.accept());
        assertThat(client.deliver(request()).outcome()).isEqualTo(AttemptOutcome.ACKNOWLEDGED);

        STUB.enqueue(Behavior.status(202, "{not json"));
        assertThat(client.deliver(request()).errorCode()).isEqualTo("MALFORMED_SUCCESS_BODY");

        STUB.enqueue(Behavior.status(202, "x".repeat(ExternalTaskClient.MAX_RESPONSE_BYTES + 1)));
        assertThat(client.deliver(request()).errorCode()).isEqualTo("SUCCESS_BODY_TOO_LARGE");

        STUB.enqueue(Behavior.respond(202, r -> "{\"accepted\": true, \"businessKey\": \""
                + r.json("$.businessKey") + "\", \"attemptId\": \"" + UUID.randomUUID() + "\"}"));
        assertThat(client.deliver(request()).errorCode()).isEqualTo("ATTEMPT_ID_MISMATCH");

        STUB.enqueue(Behavior.status(202, ""));
        assertThat(client.deliver(request()).errorCode()).isEqualTo("EMPTY_SUCCESS_BODY");

        STUB.enqueue(Behavior.status(429), Behavior.status(422), Behavior.status(404));
        assertThat(client.deliver(request())).extracting(DeliveryResult::outcome, DeliveryResult::errorCode)
                .containsExactly(AttemptOutcome.RETRYABLE_ERROR, "HTTP_429");
        assertThat(client.deliver(request())).extracting(DeliveryResult::outcome, DeliveryResult::errorCode)
                .containsExactly(AttemptOutcome.PERMANENT_ERROR, "HTTP_422");
        assertThat(client.deliver(request())).extracting(DeliveryResult::outcome, DeliveryResult::errorCode)
                .containsExactly(AttemptOutcome.PROTOCOL_ERROR, "UNEXPECTED_STATUS");
        awaitServerReleased();
    }

    @Test
    void connectFailureIsRetryable() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        try (ExternalTaskClient offline = new ExternalTaskClient(properties(URI.create("http://127.0.0.1:" + port)))) {
            DeliveryResult result = assertTimeoutPreemptively(HARD_LIMIT, () -> offline.deliver(request()));
            assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_ERROR);
            assertThat(result.errorCode()).isIn("CONNECT_FAILED", "CONNECT_TIMEOUT");
            assertThat(result.httpStatus()).isNull();
        }
    }

    @Test
    void leaseMustCoverTheWholeExchangePlusAllowance() {
        DeliveryProperties props = properties(STUB.baseUrl());
        assertThat(props.exchangeDeadline()).isEqualTo(CONNECT.plus(REQUEST));
        assertThat(props.leaseDuration())
                .isGreaterThan(props.exchangeDeadline().plus(DeliveryProperties.COMPLETION_ALLOWANCE));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new DeliveryProperties(false, STUB.baseUrl(), "w",
                Duration.ofSeconds(1), 1, Duration.ofSeconds(2), CONNECT, REQUEST, props.backoff()))
                .hasMessageContaining("lease-duration");
    }

    /** Строго ограниченное ожидание, пока сервер не освободит обработчик: соединение закрыто клиентом. */
    private static void awaitServerReleased() {
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            while (STUB.activeExchanges() > 0) {
                Thread.sleep(10);
            }
        });
    }

    private static DeliveryProperties properties(URI baseUrl) {
        return new DeliveryProperties(false, baseUrl, "client-test", Duration.ofSeconds(1), 1, Duration.ofSeconds(5),
                CONNECT, REQUEST, new DeliveryProperties.Backoff(Duration.ofSeconds(1), Duration.ofSeconds(10), 0.0));
    }

    private static ExternalTaskClient.DeliveryRequest request() {
        return new ExternalTaskClient.DeliveryRequest(1, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Заголовок", "Описание");
    }
}
