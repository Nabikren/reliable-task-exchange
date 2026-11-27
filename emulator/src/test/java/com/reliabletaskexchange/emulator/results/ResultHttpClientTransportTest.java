package com.reliabletaskexchange.emulator.results;

import static org.assertj.core.api.Assertions.assertThat;

import com.reliabletaskexchange.emulator.config.EmulatorProperties;
import com.reliabletaskexchange.emulator.results.ResultHttpClient.Disposition;
import com.reliabletaskexchange.emulator.results.ResultHttpClient.SendResult;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * G02-P2-004: точная классификация транспортных сбоев callback через настоящий локальный TCP-сервер. Таймаут не
 * выдаётся за {@code CONNECTION_FAILED}, exchange отменяется, соединение закрывается клиентом.
 */
class ResultHttpClientTransportTest {

    private static final ResultDispatchTransactions.Claim CLAIM = new ResultDispatchTransactions.Claim(1L,
            UUID.randomUUID(), 1, UUID.randomUUID(), UUID.randomUUID(), "COMPLETED", Instant.parse("2032-01-01T00:00:00Z"),
            "details", false);

    @Test
    void acceptedConnectionWithoutResponseHeadersIsResponseTimeoutAndConnectionIsClosed() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                ResultHttpClient client = client(server.getLocalPort(), Duration.ofMillis(500), Duration.ofMillis(800))) {
            CompletableFuture<SendResult> send = CompletableFuture.supplyAsync(() -> client.send(CLAIM));
            long started = System.nanoTime();
            try (Socket accepted = server.accept()) {
                readRequestHead(accepted.getInputStream());
                SendResult result = send.get(5, TimeUnit.SECONDS);
                Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

                assertThat(result).isEqualTo(new SendResult(Disposition.RETRYABLE, null, "RESPONSE_TIMEOUT"));
                // В пределах общего deadline connect + request (0.5 s + 0.8 s) с запасом на планировщик.
                assertThat(elapsed).isLessThan(Duration.ofMillis(1_300 + 700));
                // Exchange отменён: клиент закрыл соединение, сервер читает EOF, а не висит.
                accepted.setSoTimeout(3_000);
                assertThat(drainUntilEof(accepted.getInputStream())).isTrue();
            }
        }
    }

    @Test
    void connectionResetAfterRequestIsConnectionFailed() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                ResultHttpClient client = client(server.getLocalPort(), Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            CompletableFuture<SendResult> send = CompletableFuture.supplyAsync(() -> client.send(CLAIM));
            Socket accepted = server.accept();
            readRequestHead(accepted.getInputStream());
            accepted.setSoLinger(true, 0); // RST вместо FIN
            accepted.close();

            assertThat(send.get(5, TimeUnit.SECONDS))
                    .isEqualTo(new SendResult(Disposition.RETRYABLE, null, "CONNECTION_FAILED"));
        }
    }

    @Test
    void refusedConnectionIsConnectionFailedNotTimeout() throws Exception {
        int closedPort;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = probe.getLocalPort();
        }
        try (ResultHttpClient client = client(closedPort, Duration.ofSeconds(1), Duration.ofSeconds(1))) {
            assertThat(client.send(CLAIM)).isEqualTo(new SendResult(Disposition.RETRYABLE, null, "CONNECTION_FAILED"));
        }
    }

    @Test
    void successfulExchangeAfterFailuresIsDelivered() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                ResultHttpClient client = client(server.getLocalPort(), Duration.ofSeconds(1), Duration.ofSeconds(2))) {
            CompletableFuture<SendResult> send = CompletableFuture.supplyAsync(() -> client.send(CLAIM));
            try (Socket accepted = server.accept()) {
                readRequestHead(accepted.getInputStream());
                accepted.getOutputStream().write("HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                accepted.getOutputStream().flush();
                assertThat(send.get(5, TimeUnit.SECONDS)).isEqualTo(new SendResult(Disposition.DELIVERED, 202, null));
            }
        }
    }

    @Test
    void causeChainIsClassifiedPrecisely() {
        // Connect timeout детерминированно не воспроизводится на loopback в CI — проверяется цепочка причин,
        // в которой его доставляет JDK HttpClient (ExecutionException -> HttpConnectTimeoutException).
        assertThat(ResultHttpClient.transportCode(new ExecutionException(new HttpConnectTimeoutException("connect"))))
                .isEqualTo("CONNECT_TIMEOUT");
        assertThat(ResultHttpClient.transportCode(new ExecutionException(new CompletionException(
                new HttpConnectTimeoutException("connect"))))).isEqualTo("CONNECT_TIMEOUT");
        assertThat(ResultHttpClient.transportCode(new ExecutionException(new HttpTimeoutException("request"))))
                .isEqualTo("RESPONSE_TIMEOUT");
        assertThat(ResultHttpClient.transportCode(new ExecutionException(new ConnectException("refused"))))
                .isEqualTo("CONNECTION_FAILED");
        assertThat(ResultHttpClient.transportCode(new ExecutionException(new IOException("reset"))))
                .isEqualTo("CONNECTION_FAILED");
    }

    @Test
    void statusClassificationMatchesContract() {
        for (int status : new int[] {200, 201, 202, 204, 299}) {
            assertThat(ResultHttpClient.classify(status)).as("%s", status).isEqualTo(Disposition.DELIVERED);
        }
        for (int status : new int[] {408, 425, 429, 500, 502, 503, 504, 599}) {
            assertThat(ResultHttpClient.classify(status)).as("%s", status).isEqualTo(Disposition.RETRYABLE);
        }
        for (int status : new int[] {100, 300, 301, 302, 304, 400, 401, 403, 404, 405, 407, 409, 410, 413, 415, 422,
                424, 426, 428, 431, 451, 499}) {
            assertThat(ResultHttpClient.classify(status)).as("%s", status).isEqualTo(Disposition.PERMANENT);
        }
    }

    private static ResultHttpClient client(int port, Duration connectTimeout, Duration requestTimeout) {
        return new ResultHttpClient(new EmulatorProperties.Results(true, URI.create("http://127.0.0.1:" + port),
                Duration.ofSeconds(1), 10, connectTimeout, requestTimeout, Duration.ofSeconds(30), Duration.ofSeconds(1),
                Duration.ofMinutes(1)));
    }

    /** Читает заголовки HTTP-запроса до пустой строки (тело не нужно). */
    private static void readRequestHead(InputStream in) throws IOException {
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (matched < end.length) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("client closed before sending request head");
            }
            matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
        }
    }

    private static boolean drainUntilEof(InputStream in) throws IOException {
        byte[] buffer = new byte[1024];
        try {
            while (true) {
                int n = in.read(buffer);
                if (n < 0) {
                    return true;
                }
            }
        } catch (SocketTimeoutException ex) {
            return false;
        } catch (IOException ex) {
            return true; // reset при закрытии клиентом — тоже освобождённое соединение
        }
    }
}
