package com.reliabletaskexchange.backend.support;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Настоящий локальный HTTP-сервер (JDK {@code HttpServer}) на случайном порту, играющий роль внешнего
 * сервиса контракта v1. Поведение задаётся очередью сценариев; без сценария — корректный {@code 202}.
 */
public final class ExternalServiceStub implements AutoCloseable {

    /** Полученный запрос. */
    public record Received(String method, String path, Map<String, List<String>> headers, String body) {

        public String json(String path) {
            return JsonPath.read(body, path).toString();
        }
    }

    /** Режим тела ответа. */
    public enum BodyMode {
        /** Обычное тело фиксированной длины. */
        NORMAL,
        /** Заголовки и начало тела отправлены сразу, тело не завершается (поток по байту), пока клиент не закроет. */
        STALL,
        /** Chunked-тело, которое пишется без конца, пока клиент не закроет соединение. */
        ENDLESS
    }

    /** Ответ сценария. {@code dropConnection} — прочитать запрос и закрыть соединение без ответа. */
    public record Behavior(int status, Function<Received, String> body, boolean dropConnection, long delayMillis,
            BodyMode mode) {

        public Behavior(int status, Function<Received, String> body, boolean dropConnection, long delayMillis) {
            this(status, body, dropConnection, delayMillis, BodyMode.NORMAL);
        }

        /** {@code status} и заголовки немедленно, начало тела, затем тело не завершается. */
        public static Behavior stallBodyAfterHeaders(int status) {
            return new Behavior(status, r -> "{\"accepted\": true, ", false, 0, BodyMode.STALL);
        }

        /** {@code 202} и бесконечное chunked-тело. */
        public static Behavior endlessBody() {
            return new Behavior(202, r -> "", false, 0, BodyMode.ENDLESS);
        }

        public static Behavior accept() {
            return new Behavior(202, r -> "{\"accepted\": true, \"businessKey\": \"" + r.json("$.businessKey")
                    + "\", \"attemptId\": \"" + r.json("$.attemptId") + "\"}", false, 0);
        }

        public static Behavior status(int status) {
            return new Behavior(status, r -> "{\"error\": \"stub\"}", false, 0);
        }

        public static Behavior status(int status, String body) {
            return new Behavior(status, r -> body, false, 0);
        }

        public static Behavior respond(int status, Function<Received, String> body) {
            return new Behavior(status, body, false, 0);
        }

        public static Behavior dropAfterReading() {
            return new Behavior(0, r -> "", true, 0);
        }

        public Behavior delayed(long millis) {
            return new Behavior(status, body, dropConnection, millis, mode);
        }
    }

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Behavior> script = new ConcurrentLinkedQueue<>();
    private volatile Behavior fallback = Behavior.accept();
    private final AtomicInteger activeExchanges = new AtomicInteger();
    private final AtomicLong lastStreamedBytes = new AtomicLong();
    /** Максимальная длительность режимов STALL/ENDLESS, если клиент так и не закрыл соединение. */
    static final long STREAM_LIMIT_MILLIS = 10_000;

    public ExternalServiceStub() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.createContext("/", this::handle);
        server.start();
    }

    public URI baseUrl() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    public void enqueue(Behavior... behaviors) {
        script.addAll(List.of(behaviors));
    }

    public void setFallback(Behavior behavior) {
        this.fallback = behavior;
    }

    public void reset() {
        script.clear();
        received.clear();
        fallback = Behavior.accept();
    }

    public List<Received> received() {
        return new ArrayList<>(received);
    }

    /** Число обработчиков, которые ещё держат запрос (ответ не завершён). */
    public int activeExchanges() {
        return activeExchanges.get();
    }

    /** Сколько байт тела записал последний обмен в режиме STALL/ENDLESS до закрытия соединения клиентом. */
    public long lastStreamedBytes() {
        return lastStreamedBytes.get();
    }

    private void handle(HttpExchange exchange) throws IOException {
        activeExchanges.incrementAndGet();
        try {
            doHandle(exchange);
        } finally {
            activeExchanges.decrementAndGet();
        }
    }

    private void doHandle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Received request = new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                Map.copyOf(exchange.getRequestHeaders()), body);
        received.add(request);
        Behavior behavior = script.poll();
        if (behavior == null) {
            behavior = fallback;
        }
        try {
            if (behavior.delayMillis() > 0) {
                Thread.sleep(behavior.delayMillis());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        if (behavior.dropConnection()) {
            // Запрос принят и «исполнен», но ответ теряется: соединение закрывается без статуса.
            exchange.close();
            return;
        }
        if (behavior.mode() != BodyMode.NORMAL) {
            stream(exchange, behavior, request);
            return;
        }
        byte[] out = behavior.body().apply(request).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (out.length == 0) {
            exchange.sendResponseHeaders(behavior.status(), -1);
        } else {
            exchange.sendResponseHeaders(behavior.status(), out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        }
        exchange.close();
    }

    /**
     * Заголовки уходят сразу (chunked), затем тело пишется частями, пока запись не упадёт — это значит, что
     * клиент закрыл соединение. Для STALL пишется по одному пробелу каждые 20 мс (тело «начато, но не
     * завершено»), для ENDLESS — блоки по 64 КиБ. Ограничено {@link #STREAM_LIMIT_MILLIS}.
     */
    private void stream(HttpExchange exchange, Behavior behavior, Received request) {
        long written = 0;
        long deadline = System.nanoTime() + STREAM_LIMIT_MILLIS * 1_000_000;
        try {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(behavior.status(), 0);
            OutputStream os = exchange.getResponseBody();
            byte[] prefix = behavior.body().apply(request).getBytes(StandardCharsets.UTF_8);
            os.write(prefix);
            os.flush();
            written += prefix.length;
            byte[] block = behavior.mode() == BodyMode.ENDLESS ? new byte[64 * 1024] : new byte[] {' '};
            java.util.Arrays.fill(block, (byte) ' ');
            while (System.nanoTime() < deadline) {
                os.write(block);
                os.flush();
                written += block.length;
                if (behavior.mode() == BodyMode.STALL) {
                    Thread.sleep(20);
                }
            }
            os.close();
        } catch (IOException ex) {
            // Клиент закрыл соединение — ожидаемое завершение режима.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            lastStreamedBytes.set(written);
            exchange.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
