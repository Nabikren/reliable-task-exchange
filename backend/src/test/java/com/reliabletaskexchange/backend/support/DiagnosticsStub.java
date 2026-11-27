package com.reliabletaskexchange.backend.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** Настоящий локальный HTTP-сервер вместо diagnostics API эмулятора: {@code GET /api/diagnostics/operations/*}. */
public final class DiagnosticsStub implements AutoCloseable {

    /** Ответ на один запрос: статус, тело по businessKey из пути, задержка до заголовков. */
    public record Reply(int status, Function<String, byte[]> body, long delayMillis) {

        public static Reply json(int status, Function<String, String> body) {
            return new Reply(status, bk -> body.apply(bk).getBytes(StandardCharsets.UTF_8), 0);
        }

        public static Reply raw(int status, byte[] body) {
            return new Reply(status, bk -> body, 0);
        }

        public Reply delayed(long millis) {
            return new Reply(status, body, millis);
        }
    }

    private final HttpServer server;
    private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<String> requested = new CopyOnWriteArrayList<>();

    public DiagnosticsStub() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.createContext("/", this::handle);
        server.start();
    }

    public URI baseUrl() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    public void enqueue(Reply reply) {
        replies.add(reply);
    }

    public List<String> requested() {
        return List.copyOf(requested);
    }

    public void reset() {
        replies.clear();
        requested.clear();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        requested.add(exchange.getRequestMethod() + " " + path);
        String bk = path.substring(path.lastIndexOf('/') + 1);
        Reply reply = replies.poll();
        if (reply == null) {
            reply = Reply.json(404, k -> "{\"code\":\"OPERATION_NOT_FOUND\"}");
        }
        try {
            if (reply.delayMillis() > 0) {
                Thread.sleep(reply.delayMillis());
            }
            byte[] body = reply.body().apply(bk);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException ex) {
            // клиент мог уже отменить обмен по deadline
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
