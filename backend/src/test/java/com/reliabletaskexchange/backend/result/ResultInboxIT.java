package com.reliabletaskexchange.backend.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.backend.support.AbstractResultIT;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Inbox результатов: каждый вызов сохраняется, логическое сообщение идемпотентно, порядок — arrival_seq. */
class ResultInboxIT extends AbstractResultIT {

    @Autowired
    private DataSource dataSource;

    @Test
    void validCompletedResultConfirmsExecutionWithoutUserAuthentication() {
        UUID taskId = createTask("Нормальный результат");
        deliverAccepted(taskId);
        UUID bk = businessKey(taskId);
        UUID messageId = UUID.randomUUID();

        HttpResponse<String> response = callback(result(messageId, bk, "COMPLETED", "2033-01-01T10:00:00Z", "Готово"));

        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(JsonPath.<String>read(response.body(), "$.outcome")).isEqualTo("ACCEPTED");
        Map<String, Object> state = jdbc.queryForMap("select * from task_result_state where task_id = ?", taskId);
        assertThat(state.get("confirmed_message_id")).isEqualTo(messageId);
        assertThat(state.get("current_result_status")).isEqualTo("COMPLETED");
        assertThat(auditTypes(taskId)).endsWith("RESULT_FIRST_ACCEPTED", "EXECUTION_CONFIRMED");
        // Доставка и результат — разные модели: статус доставки не изменился.
        assertThat(jdbc.queryForObject("select status from task where task_id = ?", String.class, taskId))
                .isEqualTo("DELIVERY_ACCEPTED");
    }

    @Test
    void malformedJsonIsPersistedAsRejectedReceiptWithoutBusinessFact() {
        byte[] body = "{\"schemaVersion\":1,\"messageId\":\"x\",\"resultStatus\":".getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> response = callback(body);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo("MALFORMED_JSON");
        long seq = ((Number) JsonPath.read(response.body(), "$.arrivalSeq")).longValue();
        Map<String, Object> receipt = jdbc.queryForMap("select * from task_result_receipt where arrival_seq = ?", seq);
        assertThat(receipt).containsEntry("outcome", "MALFORMED_JSON").containsEntry("http_status", 400)
                .containsEntry("body_truncated", false).containsEntry("observed_bytes", body.length)
                .containsEntry("message_id", null).containsEntry("task_id", null);
        assertThat((byte[]) receipt.get("raw_payload")).isEqualTo(body);
        assertThat(receipt.get("body_sha256")).isEqualTo(IncomingResult.sha256Hex(body));
        assertThat(count("select count(*) from task_result_message where created_by_arrival_seq = ?", seq)).isZero();
    }

    @Test
    void oversizedBodyIsReadOnlyUpToTheLimitAndPersistedAsPrefix() throws Exception {
        // Объявлено 2 MiB, отправляется непрерывным потоком; сервер читает не больше предела + 1 байт.
        int declared = 2 * 1024 * 1024;
        long started = System.nanoTime();
        String response;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(20_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /api/external/results HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + declared + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] chunk = new byte[8192];
            java.util.Arrays.fill(chunk, (byte) 'a');
            try {
                for (int sent = 0; sent < declared; sent += chunk.length) {
                    out.write(chunk);
                }
                out.flush();
            } catch (java.io.IOException closedEarly) {
                // сервер вправе закрыть соединение, не дочитав лишнее тело
            }
            InputStream in = socket.getInputStream();
            response = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(response).startsWith("HTTP/1.1 400").contains("PAYLOAD_TOO_LARGE");
        assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(20));

        Map<String, Object> receipt = jdbc.queryForMap(
                "select * from task_result_receipt where outcome = 'PAYLOAD_TOO_LARGE' order by arrival_seq desc limit 1");
        assertThat(receipt).containsEntry("body_truncated", true).containsEntry("observed_bytes", 4097)
                .containsEntry("declared_length", (long) declared).containsEntry("http_status", 400);
        assertThat((byte[]) receipt.get("raw_payload")).hasSize(512);
    }

    @Test
    void unknownBusinessKeyAndUnsupportedSchemaArePermanentRejectionsWithReceipts() {
        UUID unknownMessage = UUID.randomUUID();
        HttpResponse<String> unknown = callback(result(unknownMessage, UUID.randomUUID(), "COMPLETED",
                "2033-01-01T10:00:00Z", "Нет такого"));
        assertThat(unknown.statusCode()).isEqualTo(422);
        assertThat(JsonPath.<String>read(unknown.body(), "$.code")).isEqualTo("UNKNOWN_BUSINESS_KEY");
        assertThat(jdbc.queryForMap("select outcome, task_id, message_id from task_result_receipt where message_id = ?",
                unknownMessage)).containsEntry("outcome", "UNKNOWN_BUSINESS_KEY").containsEntry("task_id", null);
        assertThat(count("select count(*) from task_result_message where message_id = ?", unknownMessage)).isZero();

        UUID taskId = createTask("Версия схемы");
        HttpResponse<String> v2 = callback(result(UUID.randomUUID(), businessKey(taskId), "COMPLETED",
                "2033-01-01T10:00:00Z", "v2").replace("\"schemaVersion\":1", "\"schemaVersion\":2"));
        assertThat(v2.statusCode()).isEqualTo(422);
        assertThat(JsonPath.<String>read(v2.body(), "$.code")).isEqualTo("SCHEMA_VERSION_UNSUPPORTED");

        HttpResponse<String> badStatus = callback(result(UUID.randomUUID(), businessKey(taskId), "DONE",
                "2033-01-01T10:00:00Z", "x"));
        assertThat(badStatus.statusCode()).isEqualTo(400);
        assertThat(JsonPath.<String>read(badStatus.body(), "$.field")).isEqualTo("resultStatus");
        assertThat(count("select count(*) from task_result_state where task_id = ?", taskId)).isZero();
    }

    @Test
    void exactReplayIsDuplicateEvenWithDifferentJsonFormattingAndConflictIsRejected() {
        UUID taskId = createTask("Повтор и конфликт");
        UUID bk = businessKey(taskId);
        UUID messageId = UUID.randomUUID();
        assertThat(callback(result(messageId, bk, "COMPLETED", "2033-01-01T10:00:00Z", "Готово")).statusCode())
                .isEqualTo(202);

        // Другой порядок полей, пробелы, другое смещение того же момента, пробелы вокруг details.
        String reformatted = "{ \"details\" : \"  Готово \", \"externalCreatedAt\":\"2033-01-01T13:00:00+03:00\","
                + " \"resultStatus\":\"COMPLETED\", \"businessKey\":\"" + bk.toString().toUpperCase() + "\","
                + " \"messageId\":\"" + messageId + "\", \"schemaVersion\" : 1 }";
        HttpResponse<String> replay = callback(reformatted);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(replay.body(), "$.outcome")).isEqualTo("DUPLICATE");
        assertThat(JsonPath.<Boolean>read(replay.body(), "$.duplicate")).isTrue();

        HttpResponse<String> conflict = callback(result(messageId, bk, "COMPLETED", "2033-01-01T10:00:00Z", "Иначе"));
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(JsonPath.<String>read(conflict.body(), "$.code")).isEqualTo("MESSAGE_ID_CONFLICT");

        assertThat(count("select count(*) from task_result_message where message_id = ?", messageId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select details from task_result_message where message_id = ?", String.class,
                messageId)).isEqualTo("Готово");
        assertThat(jdbc.queryForList("select outcome from task_result_receipt where message_id = ? order by arrival_seq",
                String.class, messageId)).containsExactly("ACCEPTED", "DUPLICATE", "MESSAGE_ID_CONFLICT");
        assertThat(auditTypes(taskId)).containsSubsequence("RESULT_FIRST_ACCEPTED", "EXECUTION_CONFIRMED",
                "RESULT_DUPLICATE_RECEIVED", "RESULT_CONFLICT_RECEIVED");
        assertThat(auditTypes(taskId)).filteredOn("EXECUTION_CONFIRMED"::equals).hasSize(1);
    }

    @Test
    void arrivalOrderNotExternalTimestampDefinesCurrentAndCompletionIsMonotonic() throws Exception {
        UUID taskId = createTask("Старое после нового");
        UUID bk = businessKey(taskId);
        UUID completed = UUID.randomUUID();
        UUID lateStarted = UUID.randomUUID();
        callback(result(completed, bk, "COMPLETED", "2033-01-01T10:00:05Z", "Готово"));
        // Более старое по внешнему времени сообщение приходит позже: оно текущее, но факт не откатывается.
        callback(result(lateStarted, bk, "STARTED", "2033-01-01T10:00:00Z", "Начато"));

        Map<String, Object> state = jdbc.queryForMap("select * from task_result_state where task_id = ?", taskId);
        assertThat(state.get("current_message_id")).isEqualTo(lateStarted);
        assertThat(state.get("current_result_status")).isEqualTo("STARTED");
        assertThat(state.get("confirmed_message_id")).isEqualTo(completed);

        getAs(operator, "/api/operator/tasks/" + taskId + "/result").andExpect(status().isOk())
                .andExpect(jsonPath("$.businessStatus").value("COMPLETED"))
                .andExpect(jsonPath("$.currentResult.resultStatus").value("STARTED"))
                .andExpect(jsonPath("$.confirmedCompletion.confirmed").value(true))
                .andExpect(jsonPath("$.confirmedCompletion.messageId").value(completed.toString()))
                .andExpect(jsonPath("$.receipts.length()").value(2))
                .andExpect(jsonPath("$.receipts[0].rawPayload").doesNotExist());
        getAs(initiatorName, "/api/initiator/tasks/" + taskId).andExpect(status().isOk())
                .andExpect(jsonPath("$.businessStatus").value("COMPLETED"))
                .andExpect(jsonPath("$.resultSummary").value("Готово"));

        // БД сама запрещает откат текущего сообщения и снятие подтверждения.
        assertThatThrownBy(() -> jdbc.update("update task_result_state set confirmed_message_id = null,"
                + " confirmed_arrival_seq = null, confirmed_at = null, version = version + 1 where task_id = ?", taskId))
                .hasMessageContaining("monotonic");
        assertThatThrownBy(() -> jdbc.update("update task_result_state set current_arrival_seq = 1,"
                + " version = version + 1 where task_id = ?", taskId)).hasMessageContaining("arrival order");
    }

    @Test
    void earlierArrivalCommittingLaterCannotOverrideNewerCurrentMessage() throws Exception {
        UUID taskId = createTask("Обратный порядок commit");
        UUID bk = businessKey(taskId);
        UUID early = UUID.randomUUID();
        UUID late = UUID.randomUUID();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = dataSource.getConnection()) {
            // Ранний запрос получит arrival_seq и встанет на advisory-блокировке своего messageId.
            holder.createStatement().execute("select pg_advisory_lock(hashtextextended('" + early + "', 5))");
            Future<HttpResponse<String>> earlyCall = pool.submit(
                    () -> callback(result(early, bk, "COMPLETED", "2033-01-01T10:00:00Z", "Раннее")));
            awaitWaiter();
            long earlySeq = jdbc.queryForObject("select last_value from task_result_arrival_seq", Long.class);
            // Поздний запрос получает больший номер и фиксируется первым.
            assertThat(callback(result(late, bk, "STARTED", "2033-01-01T10:00:01Z", "Позднее")).statusCode())
                    .isEqualTo(202);
            holder.createStatement().execute("select pg_advisory_unlock(hashtextextended('" + early + "', 5))");
            assertThat(earlyCall.get(20, TimeUnit.SECONDS).statusCode()).isEqualTo(202);

            Map<String, Object> state = jdbc.queryForMap("select * from task_result_state where task_id = ?", taskId);
            assertThat(state.get("current_message_id")).isEqualTo(late);
            assertThat(state.get("confirmed_message_id")).isEqualTo(early);
            assertThat(jdbc.queryForObject("select created_by_arrival_seq from task_result_message where message_id = ?",
                    Long.class, early)).isEqualTo(earlySeq);
            assertThat(jdbc.queryForObject("select created_by_arrival_seq from task_result_message where message_id = ?",
                    Long.class, late)).isGreaterThan(earlySeq);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDuplicatesCreateOneLogicalMessageAndOneConfirmation() throws Exception {
        UUID taskId = createTask("Гонка дублей");
        String body = result(UUID.randomUUID(), businessKey(taskId), "COMPLETED", "2033-01-01T10:00:00Z", "Готово");

        List<Integer> statuses = race(16, i -> () -> callback(body).statusCode());

        assertThat(statuses).filteredOn(s -> s == 202).hasSize(1);
        assertThat(statuses).filteredOn(s -> s == 200).hasSize(15);
        assertThat(count("select count(*) from task_result_receipt where task_id = ?", taskId)).isEqualTo(16);
        assertThat(count("select count(*) from task_result_message where task_id = ?", taskId)).isEqualTo(1);
        assertThat(auditTypes(taskId)).filteredOn("EXECUTION_CONFIRMED"::equals).hasSize(1);
    }

    @Test
    void concurrentDifferentMessagesOfOneTaskKeepTheLatestArrivalCurrent() throws Exception {
        UUID taskId = createTask("Гонка разных сообщений");
        UUID bk = businessKey(taskId);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ids.add(UUID.randomUUID());
        }

        List<Integer> statuses = race(12, i -> () -> callback(result(ids.get(i), bk, i == 5 ? "COMPLETED" : "STARTED",
                "2033-01-01T10:00:0" + (i % 10) + "Z", "Сообщение " + i)).statusCode());

        assertThat(statuses).containsOnly(202);
        Map<String, Object> state = jdbc.queryForMap("select * from task_result_state where task_id = ?", taskId);
        long maxSeq = jdbc.queryForObject("select max(created_by_arrival_seq) from task_result_message where task_id = ?",
                Long.class, taskId);
        assertThat(state.get("current_arrival_seq")).isEqualTo(maxSeq);
        assertThat(state.get("confirmed_message_id")).isEqualTo(ids.get(5));
        // Каждое изменение проекции — CAS с версией +1; изменений не больше, чем сообщений.
        assertThat((Long) state.get("version")).isBetween(1L, 12L);
        assertThat(count("select count(*) from task_result_message where task_id = ?", taskId)).isEqualTo(12);
    }

    @Test
    void receiptsAndMessagesAreAppendOnly() {
        UUID taskId = createTask("Append-only");
        callback(result(UUID.randomUUID(), businessKey(taskId), "STARTED", "2033-01-01T10:00:00Z", "x"));
        assertThatThrownBy(() -> jdbc.update("update task_result_receipt set outcome = 'DUPLICATE' where task_id = ?",
                taskId)).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("delete from task_result_receipt where task_id = ?", taskId))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("truncate task_result_receipt cascade")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("update task_result_message set details = 'y' where task_id = ?", taskId))
                .hasMessageContaining("append-only");
    }

    @Test
    void operatorSeesAllReceiptsWithoutRawBodyAndInitiatorCannot() throws Exception {
        callback("not json at all".getBytes(StandardCharsets.UTF_8));
        getAs(operator, "/api/operator/result-receipts?size=5").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].outcome").value("MALFORMED_JSON"))
                .andExpect(jsonPath("$.items[0].rawPayload").doesNotExist())
                .andExpect(jsonPath("$.items[0].bodySha256").isString());
        getAs(initiatorName, "/api/operator/result-receipts").andExpect(status().isForbidden());
        mvcAnonymous("/api/operator/result-receipts");
    }

    private void mvcAnonymous(String path) throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path))
                .andExpect(status().isUnauthorized());
    }

    private void awaitWaiter() throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Long waiting = jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database()"
                    + " and wait_event_type = 'Lock' and wait_event = 'advisory'", Long.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("callback transaction did not reach the advisory lock");
    }

    private static <T> List<T> race(int parallel, java.util.function.IntFunction<Callable<T>> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < parallel; i++) {
                Callable<T> call = task.apply(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) {
                out.add(f.get(60, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }
}
