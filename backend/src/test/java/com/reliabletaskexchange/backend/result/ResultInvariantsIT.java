package com.reliabletaskexchange.backend.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.backend.support.AbstractResultIT;
import com.reliabletaskexchange.backend.support.DiagnosticsStub.Reply;
import com.reliabletaskexchange.backend.support.ExternalServiceStub.Behavior;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * C05R1: дубль участвует в порядке получения, подтверждённое исполнение завершает инцидент, локальный снимок
 * сверки согласован, невозможные счётчики diagnostics отвергаются.
 */
class ResultInvariantsIT extends AbstractResultIT {

    @org.springframework.beans.factory.annotation.Autowired
    private javax.sql.DataSource dataSource;

    private Map<String, Object> state(UUID taskId) {
        return jdbc.queryForMap("select * from task_result_state where task_id = ?", taskId);
    }

    private long seqOf(HttpResponse<String> response) {
        return ((Number) JsonPath.read(response.body(), "$.arrivalSeq")).longValue();
    }

    // R07-P2-001 ------------------------------------------------------------------------------------------

    @Test
    void duplicateWithLatestArrivalBecomesCurrentWithoutRepeatingTheFact() throws Exception {
        UUID taskId = createTask("Дубль становится текущим");
        UUID bk = businessKey(taskId);
        UUID m1 = UUID.randomUUID();
        UUID m2 = UUID.randomUUID();
        String completed = result(m1, bk, "COMPLETED", "2033-01-01T10:00:05Z", "Готово");
        long seq1 = seqOf(callback(completed));
        long seq2 = seqOf(callback(result(m2, bk, "STARTED", "2033-01-01T10:00:00Z", "Начато")));
        HttpResponse<String> dup = callback(completed);
        long seq3 = seqOf(dup);

        assertThat(dup.statusCode()).isEqualTo(200);
        assertThat(seq1).isLessThan(seq2);
        assertThat(seq2).isLessThan(seq3);
        Map<String, Object> state = state(taskId);
        assertThat(state.get("current_message_id")).isEqualTo(m1);
        assertThat(state.get("current_result_status")).isEqualTo("COMPLETED");
        assertThat(state.get("current_arrival_seq")).isEqualTo(seq3);
        assertThat(state.get("confirmed_message_id")).isEqualTo(m1);
        assertThat(state.get("confirmed_arrival_seq")).isEqualTo(seq1);
        assertThat(count("select count(*) from task_result_message where task_id = ?", taskId)).isEqualTo(2);
        assertThat(count("select count(*) from task_result_receipt where task_id = ?", taskId)).isEqualTo(3);
        assertThat(auditTypes(taskId)).filteredOn("EXECUTION_CONFIRMED"::equals).hasSize(1);
        assertThat(jdbc.queryForObject("select details ->> 'becameCurrent' from task_audit_event where task_id = ?"
                + " and event_type = 'RESULT_DUPLICATE_RECEIVED'", String.class, taskId)).isEqualTo("true");
        getAs(operator, "/api/operator/tasks/" + taskId + "/result")
                .andExpect(jsonPath("$.currentResult.messageId").value(m1.toString()))
                .andExpect(jsonPath("$.currentResult.arrivalSeq").value(seq3))
                .andExpect(jsonPath("$.confirmedCompletion.arrivalSeq").value(seq1));

        // Конфликт того же messageId текущим не становится.
        callback(result(m1, bk, "COMPLETED", "2033-01-01T10:00:05Z", "Иначе"));
        assertThat(state(taskId).get("current_arrival_seq")).isEqualTo(seq3);
    }

    @Test
    void earlierOccurrenceOfSameMessageCommittingLaterDoesNotRollBackOrFakeFirstArrival() throws Exception {
        UUID taskId = createTask("Обратный commit одного messageId");
        UUID bk = businessKey(taskId);
        String body = result(UUID.randomUUID(), bk, "COMPLETED", "2033-01-01T10:00:00Z", "Готово");
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicLong earlySeq = new AtomicLong();
        ARRIVAL_PROBE.set(seq -> {
            if (first.compareAndSet(true, false)) {
                earlySeq.set(seq);
                blocked.countDown();
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Раннее вхождение получило номер и остановилось до любых блокировок.
            Future<HttpResponse<String>> early = pool.submit(() -> callback(body));
            assertThat(blocked.await(20, TimeUnit.SECONDS)).isTrue();
            // Позднее вхождение того же messageId с бОльшим номером фиксируется первым и создаёт сообщение.
            HttpResponse<String> late = callback(body);
            assertThat(late.statusCode()).isEqualTo(202);
            long lateSeq = seqOf(late);
            assertThat(lateSeq).isGreaterThan(earlySeq.get());
            release.countDown();
            HttpResponse<String> earlyResponse = early.get(20, TimeUnit.SECONDS);
            assertThat(earlyResponse.statusCode()).isEqualTo(200);
            assertThat(seqOf(earlyResponse)).isEqualTo(earlySeq.get());

            Map<String, Object> state = state(taskId);
            assertThat(state.get("current_arrival_seq")).isEqualTo(lateSeq);
            assertThat(state.get("confirmed_arrival_seq")).isEqualTo(lateSeq);
            assertThat(jdbc.queryForObject("select created_by_arrival_seq from task_result_message where task_id = ?",
                    Long.class, taskId)).isEqualTo(lateSeq);
            // «Самое раннее получение» не зависит от порядка commit.
            getAs(operator, "/api/operator/tasks/" + taskId + "/result")
                    .andExpect(jsonPath("$.messages[0].earliestArrivalSeq").value(earlySeq.get()))
                    .andExpect(jsonPath("$.messages[0].createdByArrivalSeq").value(lateSeq));
            assertThat(auditTypes(taskId)).filteredOn("EXECUTION_CONFIRMED"::equals).hasSize(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    // R07-P2-002 ------------------------------------------------------------------------------------------

    private UUID parkedTask(String title) {
        UUID taskId = createTask(title);
        deliver(taskId, Behavior.status(422));
        assertThat(jdbc.queryForObject("select state from task_incident where task_id = ?", String.class, taskId))
                .isEqualTo("OPEN");
        return taskId;
    }

    @Test
    void confirmedCompletedAutoClosesOpenIncidentOnce() throws Exception {
        UUID taskId = parkedTask("COMPLETED закрывает инцидент");
        UUID messageId = UUID.randomUUID();
        String body = result(messageId, businessKey(taskId), "COMPLETED", "2033-01-01T10:00:00Z", "Готово");
        long seq = seqOf(callback(body));

        Map<String, Object> incident = jdbc.queryForMap("select state, close_code from task_incident where task_id = ?",
                taskId);
        assertThat(incident).containsEntry("state", "AUTO_CLOSED").containsEntry("close_code", "EXECUTION_CONFIRMED");
        Map<String, Object> audit = jdbc.queryForMap("""
                select details ->> 'previousState' as previous, details ->> 'newState' as next,
                       details ->> 'closeCode' as code, details ->> 'messageId' as message,
                       details ->> 'arrivalSeq' as seq, details ->> 'generation' as generation
                from task_audit_event where task_id = ? and event_type = 'INCIDENT_AUTO_CLOSED'""", taskId);
        assertThat(audit).containsEntry("previous", "OPEN").containsEntry("next", "AUTO_CLOSED")
                .containsEntry("code", "EXECUTION_CONFIRMED").containsEntry("message", messageId.toString())
                .containsEntry("seq", String.valueOf(seq)).containsEntry("generation", "1");
        getAs(operator, "/api/operator/incidents?size=100")
                .andExpect(jsonPath("$.items[?(@.taskId=='" + taskId + "')]").isEmpty());
        // Доставка исторически остаётся проблемной, факт хранится отдельно.
        assertThat(jdbc.queryForObject("select status from task where task_id = ?", String.class, taskId))
                .isEqualTo("DELIVERY_PROBLEM");
        getAs(initiatorName, "/api/initiator/tasks/" + taskId).andExpect(jsonPath("$.businessStatus").value("COMPLETED"));

        callback(body);
        assertThat(auditTypes(taskId)).filteredOn("INCIDENT_AUTO_CLOSED"::equals).hasSize(1);
    }

    @Test
    void resolveThenCompletedKeepsResolutionAndCompletedThenResolveConflicts() throws Exception {
        UUID resolvedFirst = parkedTask("Сначала закрытие");
        resolve(operator, resolvedFirst, "r1-" + resolvedFirst, "Закрыто").andExpect(status().isOk());
        callback(result(UUID.randomUUID(), businessKey(resolvedFirst), "COMPLETED", "2033-01-01T10:00:00Z", "Позже"));
        assertThat(jdbc.queryForObject("select state from task_incident where task_id = ?", String.class, resolvedFirst))
                .isEqualTo("RESOLVED_WITHOUT_RESULT");
        assertThat(count("select count(*) from task_result_state where task_id = ? and confirmed_at is not null",
                resolvedFirst)).isEqualTo(1);
        assertThat(auditTypes(resolvedFirst)).doesNotContain("INCIDENT_AUTO_CLOSED");

        UUID completedFirst = parkedTask("Сначала результат");
        callback(result(UUID.randomUUID(), businessKey(completedFirst), "COMPLETED", "2033-01-01T10:00:00Z", "Факт"));
        resolve(operator, completedFirst, "r2-" + completedFirst, "Поздно").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EXECUTION_ALREADY_CONFIRMED"));
        assertThat(jdbc.queryForObject("select state || '/' || close_code from task_incident where task_id = ?",
                String.class, completedFirst)).isEqualTo("AUTO_CLOSED/EXECUTION_CONFIRMED");
        assertThat(count("select count(*) from task_incident where state = 'OPEN' and task_id in (?, ?)",
                resolvedFirst, completedFirst)).isZero();
    }

    @Test
    void parkedDeliveryAfterConfirmedExecutionDoesNotOpenStuckIncident() throws Exception {
        UUID taskId = createTask("Результат раньше доставки");
        callback(result(UUID.randomUUID(), businessKey(taskId), "COMPLETED", "2033-01-01T10:00:00Z", "Готово"));
        deliver(taskId, Behavior.status(422));

        assertThat(jdbc.queryForObject("select status from task_outbox where task_id = ?", String.class, taskId))
                .isEqualTo("PARKED");
        assertThat(count("select count(*) from task_incident where task_id = ?", taskId)).isZero();
        getAs(initiatorName, "/api/initiator/tasks/" + taskId).andExpect(jsonPath("$.businessStatus").value("COMPLETED"));
        getAs(operator, "/api/operator/incidents?size=100")
                .andExpect(jsonPath("$.items[?(@.taskId=='" + taskId + "')]").isEmpty());
    }

    // R07-P2-003 ------------------------------------------------------------------------------------------

    @Test
    void localReconciliationSnapshotIsConsistentUnderConcurrentChange() throws Exception {
        UUID taskId = createTask("Согласованный снимок");
        deliverAccepted(taskId);
        UUID bk = businessKey(taskId);
        String attempt = jdbc.queryForObject("select attempt_id::text from task_delivery_attempt where task_id = ?",
                String.class, taskId);
        DIAGNOSTICS.enqueue(Reply.json(200, k -> "{\"operation\":{\"businessKey\":\"" + bk + "\",\"taskId\":\""
                + taskId + "\",\"state\":\"ACCEPTED\",\"executionCount\":0,\"attemptCount\":1},\"attempts\":"
                + "[{\"attemptId\":\"" + attempt + "\"}],\"dispatches\":[]}"));
        // Между первым и остальными чтениями снимка фиксируется согласованное изменение «как у worker»:
        // доставка запаркована, статус задания и инцидент изменены одной транзакцией.
        // Изменение выполняется в отдельном потоке (своё соединение и транзакция), поток сверки ждёт его commit.
        java.util.concurrent.atomic.AtomicReference<Throwable> writerError = new java.util.concurrent.atomic.AtomicReference<>();
        SNAPSHOT_PROBE.set(id -> {
            Thread writer = new Thread(() -> {
                try (java.sql.Connection c = dataSource.getConnection()) {
                    c.setAutoCommit(false);
                    try (java.sql.Statement s = c.createStatement()) {
                        s.executeUpdate("update task_outbox set status = 'PARKED', acknowledged_at = null,"
                                + " updated_at = updated_at + interval '1 second' where task_id = '" + id + "'");
                        s.executeUpdate("update task set status = 'DELIVERY_PROBLEM', updated_at = updated_at + interval '1 second'"
                                + " where task_id = '" + id + "'");
                        s.executeUpdate("insert into task_incident (task_id, generation, state, open_reason, opened_at)"
                                + " values ('" + id + "', 1, 'OPEN', 'DELIVERY_PARKED', now())");
                    }
                    c.commit();
                } catch (Throwable ex) {
                    writerError.set(ex);
                }
            });
            writer.start();
            try {
                writer.join(20_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });

        String run = postAs(operator, "/api/operator/tasks/" + taskId + "/reconciliations", null, null)
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();

        assertThat(writerError.get()).isNull();
        String snapshot = JsonPath.<String>read(run, "$.localSnapshot.taskStatus") + "/"
                + JsonPath.read(run, "$.localSnapshot.deliveryStatus") + "/"
                + JsonPath.read(run, "$.localSnapshot.latestIncidentState");
        // Снимок целиком «до»: REPEATABLE READ видит состояние на момент первого запроса.
        assertThat(snapshot).isEqualTo("DELIVERY_ACCEPTED/ACKNOWLEDGED/null");
        assertThat(jdbc.queryForObject("select status from task_outbox where task_id = ?", String.class, taskId))
                .isEqualTo("PARKED"); // изменение действительно зафиксировано
    }

    @Test
    void impossibleDiagnosticsCountsAreInvalidNotMatched() throws Exception {
        UUID taskId = createTask("Невозможные счётчики");
        deliverAccepted(taskId);
        UUID bk = businessKey(taskId);
        callback(result(UUID.randomUUID(), bk, "COMPLETED", "2033-01-01T10:00:00Z", "Готово"));
        String attempt = jdbc.queryForObject("select attempt_id::text from task_delivery_attempt where task_id = ?",
                String.class, taskId);
        for (String counts : List.of("\"executionCount\":-1,\"attemptCount\":1", "\"executionCount\":1,\"attemptCount\":-1",
                "\"executionCount\":1,\"attemptCount\":2")) {
            DIAGNOSTICS.enqueue(Reply.json(200, k -> "{\"operation\":{\"businessKey\":\"" + bk + "\",\"taskId\":\""
                    + taskId + "\",\"state\":\"EXECUTED\"," + counts + "},\"attempts\":[{\"attemptId\":\"" + attempt
                    + "\"}],\"dispatches\":[{\"state\":\"DELIVERED\"}]}"));
            String run = postAs(operator, "/api/operator/tasks/" + taskId + "/reconciliations", null, null)
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
            assertThat(JsonPath.<String>read(run, "$.status")).as(counts).isEqualTo("EXTERNAL_UNAVAILABLE");
            assertThat(JsonPath.<String>read(run, "$.errorCode")).as(counts).isEqualTo("EXTERNAL_RESPONSE_INVALID");
        }
    }
}
