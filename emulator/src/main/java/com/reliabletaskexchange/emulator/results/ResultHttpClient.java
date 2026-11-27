package com.reliabletaskexchange.emulator.results;

import com.reliabletaskexchange.emulator.config.EmulatorProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP-клиент callback-контракта результатов ({@code docs/result-api.md}). Тело ответа получателя не читается;
 * весь обмен ограничен deadline {@code connect + request}. Никогда не бросает.
 *
 * <p>Классификация исхода:
 * <ul>
 *   <li>{@code 2xx} — {@link Disposition#DELIVERED};</li>
 *   <li>{@code 408}, {@code 425}, {@code 429}, {@code 5xx} и любой транспортный сбой — {@link Disposition#RETRYABLE};</li>
 *   <li>остальные статусы ({@code 1xx}/{@code 3xx}, прочие {@code 4xx}) — {@link Disposition#PERMANENT}.</li>
 * </ul>
 * Коды транспортных сбоев: {@code CONNECT_TIMEOUT} (не удалось установить соединение за connect-timeout),
 * {@code RESPONSE_TIMEOUT} (соединение есть, ответ не пришёл за request-timeout), {@code EXCHANGE_TIMEOUT}
 * (истёк внешний общий deadline), {@code CONNECTION_FAILED} (отказ в соединении, reset, прочий I/O). При любом
 * неуспехе exchange отменяется, чтобы не оставалось живых future и соединений.
 */
public class ResultHttpClient implements AutoCloseable {

    /** Что делать с отправкой после попытки. */
    public enum Disposition {
        /** Получатель принял сообщение ({@code 2xx}). */
        DELIVERED,
        /** Временный сбой: повтор с backoff без общего лимита. */
        RETRYABLE,
        /** Постоянный или протокольный отказ: терминальная парковка, автоматически не повторяется. */
        PERMANENT
    }

    /** Исход отправки. */
    public record SendResult(Disposition disposition, Integer httpStatus, String errorCode) {
        public boolean delivered() {
            return disposition == Disposition.DELIVERED;
        }

        static SendResult ofStatus(int status) {
            Disposition disposition = classify(status);
            return new SendResult(disposition, status, disposition == Disposition.DELIVERED ? null : "HTTP_" + status);
        }

        static SendResult transport(String errorCode) {
            return new SendResult(Disposition.RETRYABLE, null, errorCode);
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final URI endpoint;
    private final Duration requestTimeout;
    private final Duration deadline;
    private final HttpClient http;

    public ResultHttpClient(EmulatorProperties.Results config) {
        this.endpoint = config.resultsUri();
        this.requestTimeout = config.requestTimeout();
        this.deadline = config.exchangeDeadline();
        this.http = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /** Тело сообщения v1; для MALFORMED — намеренно обрезанный, неразбираемый JSON фиксированной длины. */
    public static String body(ResultDispatchTransactions.Claim claim) {
        if (claim.malformed()) {
            return "{\"schemaVersion\":1,\"messageId\":\"" + claim.messageId() + "\",\"businessKey\":\""
                    + claim.businessKey() + "\",\"resultStatus\":";
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemaVersion", 1);
        body.put("messageId", claim.messageId().toString());
        body.put("businessKey", claim.businessKey().toString());
        body.put("resultStatus", claim.resultStatus());
        body.put("externalCreatedAt", claim.externalCreatedAt().toString());
        body.put("details", claim.details());
        return JSON.writeValueAsString(body);
    }

    public SendResult send(ResultDispatchTransactions.Claim claim) {
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body(claim), StandardCharsets.UTF_8))
                .build();
        CompletableFuture<HttpResponse<Void>> exchange = http.sendAsync(request, info -> new DiscardingSubscriber());
        try {
            return SendResult.ofStatus(exchange.get(deadline.toMillis(), TimeUnit.MILLISECONDS).statusCode());
        } catch (TimeoutException ex) {
            return SendResult.transport("EXCHANGE_TIMEOUT");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return SendResult.transport("INTERRUPTED");
        } catch (ExecutionException ex) {
            return SendResult.transport(transportCode(ex));
        } catch (RuntimeException ex) {
            return SendResult.transport("CLIENT_ERROR");
        } finally {
            if (!exchange.isDone()) {
                exchange.cancel(true);
            }
        }
    }

    /** Статус ответа получателя → исход. */
    public static Disposition classify(int status) {
        if (status >= 200 && status < 300) {
            return Disposition.DELIVERED;
        }
        if (status == 408 || status == 425 || status == 429 || (status >= 500 && status < 600)) {
            return Disposition.RETRYABLE;
        }
        return Disposition.PERMANENT;
    }

    /**
     * Код транспортного сбоя по цепочке причин {@code ExecutionException}/{@code CompletionException}:
     * {@link HttpConnectTimeoutException} проверяется раньше родительского {@link HttpTimeoutException}.
     */
    static String transportCode(Throwable failure) {
        boolean responseTimeout = false;
        int depth = 0;
        for (Throwable t = failure; t != null && depth < 32; t = t.getCause(), depth++) {
            if (t instanceof HttpConnectTimeoutException) {
                return "CONNECT_TIMEOUT";
            }
            if (t instanceof HttpTimeoutException) {
                responseTimeout = true;
            }
        }
        return responseTimeout ? "RESPONSE_TIMEOUT" : "CONNECTION_FAILED";
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    /** Тело ответа получателя не нужно: подписка сразу отменяется. */
    private static final class DiscardingSubscriber implements HttpResponse.BodySubscriber<Void> {
        @Override
        public CompletionStage<Void> getBody() {
            return CompletableFuture.completedFuture(null);
        }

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
    }
}
