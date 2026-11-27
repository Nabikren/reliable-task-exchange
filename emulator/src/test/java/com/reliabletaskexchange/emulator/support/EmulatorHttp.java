package com.reliabletaskexchange.emulator.support;

import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

/** Настоящий TCP HTTP-клиент JDK к запущенному эмулятору (без MockMvc). */
public final class EmulatorHttp {

    public record Response(int status, String body) {

        public <T> T json(String path) {
            return JsonPath.read(body, path);
        }
    }

    public record TaskPayload(UUID taskId, UUID businessKey, UUID attemptId, String title, String description) {

        public static TaskPayload random(String title) {
            return new TaskPayload(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), title, "Описание");
        }

        public TaskPayload withAttempt(UUID attempt) {
            return new TaskPayload(taskId, businessKey, attempt, title, description);
        }

        public TaskPayload withNewAttempt() {
            return withAttempt(UUID.randomUUID());
        }

        public TaskPayload withTitle(String newTitle) {
            return new TaskPayload(taskId, businessKey, attemptId, newTitle, description);
        }

        public TaskPayload withTaskId(UUID newTaskId) {
            return new TaskPayload(newTaskId, businessKey, attemptId, title, description);
        }

        public String json() {
            return "{\"schemaVersion\": 1, \"taskId\": \"" + taskId + "\", \"businessKey\": \"" + businessKey
                    + "\", \"attemptId\": \"" + attemptId + "\", \"title\": \"" + title + "\", \"description\": \""
                    + description + "\"}";
        }
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final int port;

    public EmulatorHttp(int port) {
        this.port = port;
    }

    public Response submit(TaskPayload payload) {
        return post("/api/external/tasks", payload.json(), Duration.ofSeconds(30));
    }

    public Response post(String path, String body, Duration timeout) {
        return send(HttpRequest.newBuilder(uri(path)).timeout(timeout).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build());
    }

    public Response put(String path, String body) {
        return send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build());
    }

    public Response get(String path) {
        return send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(30)).GET().build());
    }

    /** Отправляет запрос и возвращает исключение клиента, если ответа не было (для режима потери ответа). */
    public Exception submitExpectingNoResponse(TaskPayload payload, Duration clientTimeout) {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/external/tasks")).timeout(clientTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.json(), StandardCharsets.UTF_8)).build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            throw new AssertionError("Unexpected response " + response.statusCode() + ": " + response.body());
        } catch (java.io.IOException ex) {
            return ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ex;
        }
    }

    private Response send(HttpRequest request) {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
