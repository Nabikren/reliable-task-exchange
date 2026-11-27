package com.reliabletaskexchange.backend.delivery;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP-клиент контракта внешнего сервиса v1 ({@code docs/external-api.md}). Никогда не бросает исключения:
 * любой исход переводится в {@link DeliveryResult}. Вызывается только вне транзакции БД.
 *
 * <h2>Общий deadline всего обмена (C03R1)</h2>
 * {@code HttpRequest.timeout} в JDK ограничивает только ожидание заголовков ответа; чтение тела после них им не
 * покрывается. Поэтому обмен выполняется через {@code sendAsync} с собственным {@link BoundedBodySubscriber},
 * а вызывающий поток ждёт результат не дольше {@link #exchangeDeadline()} = connectTimeout + requestTimeout —
 * это верхняя граница соединения, отправки, заголовков <em>и</em> тела. По истечении deadline подписка тела
 * и future обмена отменяются ({@code cancel(true)} прерывает exchange и закрывает соединение), поток не
 * остаётся висеть. Тело читается не более {@value #MAX_RESPONSE_BYTES} + 1 байт прямо во время приёма.
 *
 * <p>Асинхронная часть работает на внутреннем executor {@link HttpClient}; клиент закрывается вместе с
 * приложением ({@link #close()} → {@code shutdownNow}), что прерывает незавершённые обмены.
 *
 * <p>Учётные данные пользователей backend во внешний сервис не передаются. Тело ответа не сохраняется: в попытку
 * и аудит попадают только статус и код исхода.
 */
public class ExternalTaskClient implements AutoCloseable {

    public static final int ACCEPTED_STATUS = 202;
    static final int MAX_RESPONSE_BYTES = 8192;

    /** Тело запроса v1. */
    public record DeliveryRequest(int schemaVersion, UUID taskId, UUID businessKey, UUID attemptId, String title,
            String description) {
    }

    /** Ожидаемое тело успешного ответа. */
    record AcceptedResponse(Boolean accepted, String businessKey, String attemptId) {
    }

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final URI endpoint;
    private final Duration requestTimeout;
    private final Duration exchangeDeadline;
    private final HttpClient http;

    public ExternalTaskClient(DeliveryProperties properties) {
        this.endpoint = properties.externalTasksUri();
        this.requestTimeout = properties.requestTimeout();
        this.exchangeDeadline = properties.exchangeDeadline();
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /** Верхняя граница одного вызова {@link #deliver}: соединение, заголовки и полное тело ответа. */
    public Duration exchangeDeadline() {
        return exchangeDeadline;
    }

    public DeliveryResult deliver(DeliveryRequest request) {
        byte[] body;
        try {
            body = JSON.writeValueAsBytes(request);
        } catch (RuntimeException ex) {
            return DeliveryResult.of(AttemptOutcome.PROTOCOL_ERROR, null, "REQUEST_SERIALIZATION_FAILED",
                    "Request body could not be serialized");
        }
        HttpRequest httpRequest = HttpRequest.newBuilder(endpoint)
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        AtomicInteger headerStatus = new AtomicInteger(-1);
        AtomicReference<BoundedBodySubscriber> bodySubscriber = new AtomicReference<>();
        HttpResponse.BodyHandler<byte[]> handler = info -> {
            headerStatus.set(info.statusCode());
            if (info.statusCode() != ACCEPTED_STATUS) {
                // Для классификации неуспешных ответов тело не нужно: не ждём его и закрываем поток.
                return new DiscardingSubscriber();
            }
            BoundedBodySubscriber subscriber = new BoundedBodySubscriber(MAX_RESPONSE_BYTES);
            bodySubscriber.set(subscriber);
            return subscriber;
        };

        CompletableFuture<HttpResponse<byte[]>> exchange;
        try {
            exchange = http.sendAsync(httpRequest, handler);
        } catch (RuntimeException ex) {
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "CLIENT_ERROR", "Unexpected client failure");
        }
        try {
            HttpResponse<byte[]> response = exchange.get(exchangeDeadline.toMillis(), TimeUnit.MILLISECONDS);
            return classify(response.statusCode(), response.body(), request);
        } catch (TimeoutException ex) {
            abort(exchange, bodySubscriber);
            int status = headerStatus.get();
            if (status == ACCEPTED_STATUS) {
                return DeliveryResult.of(AttemptOutcome.UNKNOWN, status, "RESPONSE_BODY_TIMEOUT",
                        "Success status received but the body did not complete within the deadline");
            }
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, status > 0 ? status : null, "RESPONSE_TIMEOUT",
                    "Request was sent but no complete response arrived within the deadline");
        } catch (InterruptedException ex) {
            abort(exchange, bodySubscriber);
            Thread.currentThread().interrupt();
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "INTERRUPTED",
                    "Delivery was interrupted; the request may have been sent");
        } catch (ExecutionException | CancellationException ex) {
            abort(exchange, bodySubscriber);
            return classifyFailure(ex instanceof ExecutionException ? ex.getCause() : ex, headerStatus.get());
        } catch (RuntimeException ex) {
            abort(exchange, bodySubscriber);
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "CLIENT_ERROR", "Unexpected client failure");
        }
    }

    /** Освобождает поток тела и прерывает exchange. Безопасно вызывать повторно. */
    private static void abort(CompletableFuture<?> exchange, AtomicReference<BoundedBodySubscriber> subscriber) {
        BoundedBodySubscriber s = subscriber.get();
        if (s != null) {
            s.cancel();
        }
        exchange.cancel(true);
    }

    private static DeliveryResult classifyFailure(Throwable cause, int headerStatus) {
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof HttpConnectTimeoutException) {
            return DeliveryResult.of(AttemptOutcome.RETRYABLE_ERROR, null, "CONNECT_TIMEOUT",
                    "Connection was not established within the timeout");
        }
        if (cause instanceof HttpTimeoutException) {
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "RESPONSE_TIMEOUT",
                    "Request was sent but no response arrived within the timeout");
        }
        if (cause instanceof ConnectException || cause instanceof UnresolvedAddressException
                || (cause != null && (cause.getCause() instanceof ConnectException
                        || cause.getCause() instanceof UnresolvedAddressException))) {
            return DeliveryResult.of(AttemptOutcome.RETRYABLE_ERROR, null, "CONNECT_FAILED",
                    "Connection could not be established");
        }
        if (headerStatus == ACCEPTED_STATUS) {
            // Сервис начал отвечать «принято», но тело не дочитано: исход неизвестен, безопасно повторить.
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, headerStatus, "RESPONSE_BODY_LOST",
                    "Success status received but the body could not be read");
        }
        if (cause instanceof IOException) {
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "CONNECTION_LOST",
                    "Connection failed after the request may have been sent");
        }
        return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "CLIENT_ERROR", "Unexpected client failure");
    }

    private static DeliveryResult classify(int status, byte[] body, DeliveryRequest request) {
        if (status == ACCEPTED_STATUS) {
            return classifyAccepted(status, body == null ? new byte[0] : body, request);
        }
        if (status == 408 || status == 425 || status == 429 || (status >= 500 && status <= 599)) {
            return DeliveryResult.of(AttemptOutcome.RETRYABLE_ERROR, status, "HTTP_" + status,
                    "Temporary failure reported by the external service");
        }
        if (status == 400 || status == 409 || status == 422) {
            return DeliveryResult.of(AttemptOutcome.PERMANENT_ERROR, status, "HTTP_" + status,
                    "Request was rejected by the external service");
        }
        return DeliveryResult.of(AttemptOutcome.PROTOCOL_ERROR, status, "UNEXPECTED_STATUS",
                "Unexpected HTTP status " + status + "; the contract expects 202 for success");
    }

    private static DeliveryResult classifyAccepted(int status, byte[] body, DeliveryRequest request) {
        if (body.length == 0) {
            return protocol(status, "EMPTY_SUCCESS_BODY", "Success response has no body");
        }
        if (body.length > MAX_RESPONSE_BYTES) {
            return protocol(status, "SUCCESS_BODY_TOO_LARGE", "Success response body exceeds the limit");
        }
        AcceptedResponse ack;
        try {
            ack = JSON.readValue(body, AcceptedResponse.class);
        } catch (RuntimeException ex) {
            return protocol(status, "MALFORMED_SUCCESS_BODY", "Success response body is not valid JSON of the contract");
        }
        if (ack == null || !Boolean.TRUE.equals(ack.accepted())) {
            return protocol(status, "SUCCESS_NOT_ACCEPTED", "Success response does not contain accepted=true");
        }
        if (!request.businessKey().toString().equals(ack.businessKey())) {
            return protocol(status, "BUSINESS_KEY_MISMATCH", "Success response refers to another businessKey");
        }
        if (!request.attemptId().toString().equals(ack.attemptId())) {
            return protocol(status, "ATTEMPT_ID_MISMATCH", "Success response refers to another attemptId");
        }
        return DeliveryResult.of(AttemptOutcome.ACKNOWLEDGED, status, null, null);
    }

    private static DeliveryResult protocol(int status, String code, String detail) {
        return DeliveryResult.of(AttemptOutcome.PROTOCOL_ERROR, status, code, detail);
    }

    /** Прерывает незавершённые обмены и освобождает ресурсы HttpClient при остановке приложения. */
    @Override
    public void close() {
        http.shutdownNow();
    }

    /** Тело неуспешного ответа не читается: подписка сразу отменяется, результат — пустой массив. */
    private static final class DiscardingSubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final CompletableFuture<byte[]> result = CompletableFuture.completedFuture(new byte[0]);

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.cancel();
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onComplete() {
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }
    }
}
