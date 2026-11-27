package com.reliabletaskexchange.emulator.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** Настоящий локальный HTTP-сервер — будущий callback C05 {@code POST /api/external/results}. */
public final class ResultReceiverStub implements AutoCloseable {

    public record Received(String path, String body) {
    }

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Integer> statuses = new ConcurrentLinkedQueue<>();

    public ResultReceiverStub() {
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

    /** Сценарий: принять запрос и не отвечать дольше request-timeout клиента. */
    public static final int HANG = -1;
    /** Сценарий: прочитать запрос и закрыть соединение без ответа (транспортный сбой). */
    public static final int CLOSE = -2;

    /** Следующие ответы ({@code HTTP-статус}, {@link #HANG}, {@link #CLOSE}); без сценария — {@code 202}. */
    public void enqueue(Integer... codes) {
        statuses.addAll(List.of(codes));
    }

    public void reset() {
        statuses.clear();
        received.clear();
    }

    public List<Received> received() {
        return new ArrayList<>(received);
    }

    private void handle(HttpExchange exchange) throws IOException {
        received.add(new Received(exchange.getRequestURI().getPath(),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        Integer status = statuses.poll();
        if (status != null && status == HANG) {
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
            return;
        }
        if (status != null && status == CLOSE) {
            exchange.close(); // без заголовков ответа: клиент видит обрыв соединения
            return;
        }
        exchange.sendResponseHeaders(status == null ? 202 : status, -1);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
