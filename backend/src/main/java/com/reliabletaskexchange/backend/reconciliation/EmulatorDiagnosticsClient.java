package com.reliabletaskexchange.backend.reconciliation;

import com.reliabletaskexchange.backend.delivery.BoundedBodySubscriber;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Чтение {@code GET /api/diagnostics/operations/{businessKey}} эмулятора. Весь обмен ограничен deadline
 * {@code connect + request}, тело — {@code max-response-bytes}; по истечении deadline обмен отменяется.
 * Никогда не бросает: любой исход — {@link Fetch}.
 */
public class EmulatorDiagnosticsClient implements AutoCloseable {

    public enum Kind {
        OK,
        NOT_FOUND,
        HTTP_ERROR,
        TIMEOUT,
        CONNECTION_FAILED,
        TOO_LARGE,
        INTERRUPTED
    }

    public record Fetch(Kind kind, Integer httpStatus, byte[] body) {
    }

    private final ReconciliationProperties properties;
    private final HttpClient http;

    public EmulatorDiagnosticsClient(ReconciliationProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public Fetch fetch(UUID businessKey) {
        HttpRequest request = HttpRequest.newBuilder(properties.operationUri(businessKey))
                .timeout(properties.requestTimeout())
                .header("Accept", "application/json")
                .GET()
                .build();
        AtomicReference<BoundedBodySubscriber> subscriber = new AtomicReference<>();
        HttpResponse.BodyHandler<byte[]> handler = info -> {
            BoundedBodySubscriber s = new BoundedBodySubscriber(properties.maxResponseBytes());
            subscriber.set(s);
            return s;
        };
        CompletableFuture<HttpResponse<byte[]>> exchange = http.sendAsync(request, handler);
        try {
            HttpResponse<byte[]> response = exchange.get(properties.exchangeDeadline().toMillis(),
                    TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            byte[] body = response.body() == null ? new byte[0] : response.body();
            if (status == 404) {
                return new Fetch(Kind.NOT_FOUND, status, null);
            }
            if (status != 200) {
                return new Fetch(Kind.HTTP_ERROR, status, null);
            }
            if (body.length > properties.maxResponseBytes()) {
                return new Fetch(Kind.TOO_LARGE, status, null);
            }
            return new Fetch(Kind.OK, status, body);
        } catch (TimeoutException ex) {
            return new Fetch(Kind.TIMEOUT, null, null);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Fetch(Kind.INTERRUPTED, null, null);
        } catch (ExecutionException ex) {
            return new Fetch(timeoutInChain(ex) ? Kind.TIMEOUT : Kind.CONNECTION_FAILED, null, null);
        } catch (RuntimeException ex) {
            return new Fetch(Kind.CONNECTION_FAILED, null, null);
        } finally {
            if (!exchange.isDone()) {
                BoundedBodySubscriber s = subscriber.get();
                if (s != null) {
                    s.cancel();
                }
                exchange.cancel(true);
            }
        }
    }

    private static boolean timeoutInChain(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof HttpConnectTimeoutException) {
                return true;
            }
            if (t instanceof IOException && t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    @Override
    public void close() {
        http.shutdownNow();
    }
}
