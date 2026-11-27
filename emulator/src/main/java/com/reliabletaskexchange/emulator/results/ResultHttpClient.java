package com.reliabletaskexchange.emulator.results;

import com.reliabletaskexchange.emulator.config.EmulatorProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
 * весь обмен ограничен deadline {@code connect + request}, по истечении exchange отменяется. Никогда не бросает.
 */
public class ResultHttpClient implements AutoCloseable {

    /** Исход отправки. Успех — любой {@code 2xx}. */
    public record SendResult(boolean delivered, Integer httpStatus, String errorCode) {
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
            int status = exchange.get(deadline.toMillis(), TimeUnit.MILLISECONDS).statusCode();
            return status >= 200 && status < 300 ? new SendResult(true, status, null)
                    : new SendResult(false, status, "HTTP_" + status);
        } catch (TimeoutException ex) {
            exchange.cancel(true);
            return new SendResult(false, null, "TIMEOUT");
        } catch (InterruptedException ex) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            return new SendResult(false, null, "INTERRUPTED");
        } catch (ExecutionException ex) {
            return new SendResult(false, null, "CONNECTION_FAILED");
        } catch (RuntimeException ex) {
            exchange.cancel(true);
            return new SendResult(false, null, "CLIENT_ERROR");
        }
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
