package com.reliabletaskexchange.backend.delivery;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.UUID;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP-клиент контракта внешнего сервиса v1 ({@code docs/external-api.md}). Никогда не бросает исключения:
 * любой исход переводится в {@link DeliveryResult}. Вызывается только вне транзакции БД.
 *
 * <p>Учётные данные пользователей backend во внешний сервис не передаются. Тело ответа читается не более
 * {@value #MAX_RESPONSE_BYTES} байт и не сохраняется: в попытку и аудит попадают только статус и код исхода.
 */
public class ExternalTaskClient {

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
    private final HttpClient http;

    public ExternalTaskClient(DeliveryProperties properties) {
        this.endpoint = properties.externalTasksUri();
        this.requestTimeout = properties.requestTimeout();
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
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
        HttpResponse<InputStream> response;
        try {
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpConnectTimeoutException ex) {
            return DeliveryResult.of(AttemptOutcome.RETRYABLE_ERROR, null, "CONNECT_TIMEOUT",
                    "Connection was not established within the timeout");
        } catch (HttpTimeoutException ex) {
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "RESPONSE_TIMEOUT",
                    "Request was sent but no response arrived within the timeout");
        } catch (ConnectException | UnresolvedAddressException ex) {
            return DeliveryResult.of(AttemptOutcome.RETRYABLE_ERROR, null, "CONNECT_FAILED",
                    "Connection could not be established");
        } catch (IOException ex) {
            if (ex.getCause() instanceof ConnectException || ex.getCause() instanceof UnresolvedAddressException) {
                return DeliveryResult.of(AttemptOutcome.RETRYABLE_ERROR, null, "CONNECT_FAILED",
                        "Connection could not be established");
            }
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "CONNECTION_LOST",
                    "Connection failed after the request may have been sent");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "INTERRUPTED",
                    "Delivery was interrupted; the request may have been sent");
        } catch (RuntimeException ex) {
            return DeliveryResult.of(AttemptOutcome.UNKNOWN, null, "CLIENT_ERROR",
                    "Unexpected client failure");
        }
        return classify(response, request);
    }

    private DeliveryResult classify(HttpResponse<InputStream> response, DeliveryRequest request) {
        int status = response.statusCode();
        byte[] body;
        try (InputStream in = response.body()) {
            body = in.readNBytes(MAX_RESPONSE_BYTES + 1);
        } catch (IOException ex) {
            if (status == ACCEPTED_STATUS) {
                // Сервис начал отвечать «принято», но тело не дочитано: исход неизвестен, безопасно повторить.
                return DeliveryResult.of(AttemptOutcome.UNKNOWN, status, "RESPONSE_BODY_LOST",
                        "Success status received but the body could not be read");
            }
            body = new byte[0];
        }
        if (status == ACCEPTED_STATUS) {
            return classifyAccepted(status, body, request);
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
}
