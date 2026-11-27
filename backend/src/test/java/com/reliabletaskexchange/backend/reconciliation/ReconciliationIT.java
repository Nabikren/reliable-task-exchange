package com.reliabletaskexchange.backend.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.backend.support.AbstractResultIT;
import com.reliabletaskexchange.backend.support.DiagnosticsStub.Reply;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Сверка через HTTP diagnostics API (настоящий локальный HTTP-сервер): снимки неизменны, ничего не исправляется. */
class ReconciliationIT extends AbstractResultIT {

    private String attemptId(UUID taskId) {
        return jdbc.queryForObject("select attempt_id::text from task_delivery_attempt where task_id = ?"
                + " order by attempt_number desc limit 1", String.class, taskId);
    }

    private static String diagnostics(String bk, String taskId, int executionCount, List<String> attempts,
            List<String> dispatchStates) {
        StringBuilder a = new StringBuilder();
        for (int i = 0; i < attempts.size(); i++) {
            a.append(i == 0 ? "" : ",").append("{\"acceptSeq\":").append(i + 1).append(",\"attemptId\":\"")
                    .append(attempts.get(i)).append("\",\"responseDisposition\":\"ACK_SENT\"}");
        }
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < dispatchStates.size(); i++) {
            d.append(i == 0 ? "" : ",").append("{\"dispatchSeq\":").append(i + 1).append(",\"state\":\"")
                    .append(dispatchStates.get(i)).append("\"")
                    .append(dispatchStates.get(i).equals("PARKED") ? ",\"lastErrorCode\":\"HTTP_400\"" : "")
                    .append("}");
        }
        return "{\"operation\":{\"businessKey\":\"" + bk + "\",\"taskId\":\"" + taskId + "\",\"state\":\""
                + (executionCount > 0 ? "EXECUTED" : "ACCEPTED") + "\",\"executionCount\":" + executionCount
                + ",\"attemptCount\":" + attempts.size() + ",\"resultMode\":\"NORMAL\"},\"attempts\":[" + a
                + "],\"messages\":[],\"dispatches\":[" + d + "]}";
    }

    private String reconcile(UUID taskId) throws Exception {
        return postAs(operator, "/api/operator/tasks/" + taskId + "/reconciliations", null, null)
                .andExpect(status().isCreated()).andExpect(header().exists("Location"))
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    void consistentStateMatchesAndIsStoredImmutably() throws Exception {
        UUID taskId = createTask("Согласовано");
        deliverAccepted(taskId);
        UUID bk = businessKey(taskId);
        callback(result(UUID.randomUUID(), bk, "COMPLETED", "2033-01-01T10:00:00Z", "Готово"));
        DIAGNOSTICS.enqueue(Reply.json(200, k -> diagnostics(bk.toString(), taskId.toString(), 1,
                List.of(attemptId(taskId)), List.of("DELIVERED"))));

        String run = reconcile(taskId);

        assertThat(JsonPath.<String>read(run, "$.status")).isEqualTo("MATCHED");
        assertThat(JsonPath.<List<?>>read(run, "$.discrepancies")).isEmpty();
        assertThat(JsonPath.<Integer>read(run, "$.externalSnapshot.executionCount")).isEqualTo(1);
        assertThat(JsonPath.<Boolean>read(run, "$.localSnapshot.executionConfirmed")).isTrue();
        assertThat(DIAGNOSTICS.requested()).containsExactly("GET /api/diagnostics/operations/" + bk);
        String runId = JsonPath.read(run, "$.runId");
        getAs(operator, "/api/operator/reconciliations/" + runId).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("MATCHED"))
                .andExpect(jsonPath("$.operator").value(operator));
        getAs(operator, "/api/operator/tasks/" + taskId + "/reconciliations")
                .andExpect(jsonPath("$[0].runId").value(runId));
        assertThat(auditTypes(taskId)).endsWith("RECONCILIATION_RUN");
        assertThatThrownBy(() -> jdbc.update("update task_reconciliation_run set status = 'MATCHED' where task_id = ?",
                taskId)).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("delete from task_reconciliation_run where task_id = ?", taskId))
                .hasMessageContaining("append-only");
    }

    @Test
    void discrepanciesAreReportedWithStableCodesAndNothingIsFixed() throws Exception {
        UUID taskId = createTask("Расхождения");
        deliverAccepted(taskId);
        UUID bk = businessKey(taskId);
        String foreignAttempt = UUID.randomUUID().toString();
        Map<String, Object> before = snapshot(taskId);
        DIAGNOSTICS.enqueue(Reply.json(200, k -> diagnostics(bk.toString(), taskId.toString(), 2,
                List.of(foreignAttempt), List.of("PARKED", "PENDING"))));

        String run = reconcile(taskId);

        assertThat(JsonPath.<String>read(run, "$.status")).isEqualTo("DISCREPANCIES_FOUND");
        assertThat(JsonPath.<List<String>>read(run, "$.discrepancies[*].code")).containsExactlyInAnyOrder(
                "ACKNOWLEDGED_ATTEMPT_MISSING_EXTERNALLY", "EXTERNAL_ATTEMPT_UNKNOWN_TO_BACKEND",
                "EXECUTION_COUNT_ANOMALY", "EXECUTED_BUT_NOT_CONFIRMED", "RESULT_DISPATCH_PARKED",
                "RESULT_DISPATCH_PENDING");
        assertThat(snapshot(taskId)).isEqualTo(before);
    }

    @Test
    void identityMismatchIsReported() throws Exception {
        UUID taskId = createTask("Чужая идентичность");
        deliverAccepted(taskId);
        UUID bk = businessKey(taskId);
        DIAGNOSTICS.enqueue(Reply.json(200, k -> diagnostics(bk.toString(), UUID.randomUUID().toString(), 1,
                List.of(attemptId(taskId)), List.of("DELIVERED"))));

        assertThat(JsonPath.<List<String>>read(reconcile(taskId), "$.discrepancies[*].code"))
                .contains("TASK_ID_MISMATCH", "EXECUTED_BUT_NOT_CONFIRMED");
    }

    @Test
    void missingExternalOperationIsAnExplicitDiscrepancy() throws Exception {
        UUID taskId = createTask("Нет у эмулятора");
        deliverAccepted(taskId);
        DIAGNOSTICS.enqueue(Reply.json(404, k -> "{\"code\":\"OPERATION_NOT_FOUND\"}"));

        String run = reconcile(taskId);

        assertThat(JsonPath.<String>read(run, "$.status")).isEqualTo("DISCREPANCIES_FOUND");
        assertThat(JsonPath.<Integer>read(run, "$.externalHttpStatus")).isEqualTo(404);
        assertThat(JsonPath.<List<String>>read(run, "$.discrepancies[*].code"))
                .containsExactly("EXTERNAL_OPERATION_MISSING");
        assertThat(JsonPath.<Boolean>read(run, "$.discrepancies[0].backendAcknowledged")).isTrue();
    }

    @Test
    void unavailableTimeoutAndInvalidResponsesAreExplicitOutcomesNot500() throws Exception {
        UUID taskId = createTask("Недоступность");
        deliverAccepted(taskId);

        DIAGNOSTICS.enqueue(Reply.json(200, k -> "{}").delayed(3_000));
        long started = System.nanoTime();
        String timeout = reconcile(taskId);
        assertThat(System.nanoTime() - started).isLessThan(2_500_000_000L); // deadline 0.5 + 0.7 s
        assertThat(JsonPath.<String>read(timeout, "$.status")).isEqualTo("EXTERNAL_UNAVAILABLE");
        assertThat(JsonPath.<String>read(timeout, "$.errorCode")).isEqualTo("EXTERNAL_TIMEOUT");

        DIAGNOSTICS.enqueue(Reply.json(200, k -> "{\"operation\": \"broken\"}"));
        assertThat(JsonPath.<String>read(reconcile(taskId), "$.errorCode")).isEqualTo("EXTERNAL_RESPONSE_INVALID");

        DIAGNOSTICS.enqueue(Reply.json(200, k -> "not json"));
        assertThat(JsonPath.<String>read(reconcile(taskId), "$.errorCode")).isEqualTo("EXTERNAL_RESPONSE_INVALID");

        DIAGNOSTICS.enqueue(Reply.raw(200, new byte[20_000]));
        assertThat(JsonPath.<String>read(reconcile(taskId), "$.errorCode")).isEqualTo("EXTERNAL_RESPONSE_TOO_LARGE");

        DIAGNOSTICS.enqueue(Reply.json(500, k -> "{}"));
        String http500 = reconcile(taskId);
        assertThat(JsonPath.<String>read(http500, "$.errorCode")).isEqualTo("EXTERNAL_HTTP_ERROR");
        assertThat(JsonPath.<Integer>read(http500, "$.externalHttpStatus")).isEqualTo(500);

        assertThat(count("select count(*) from task_reconciliation_run where task_id = ?"
                + " and status = 'EXTERNAL_UNAVAILABLE'", taskId)).isEqualTo(5);
    }

    @Test
    void reconciliationIsOperatorOnlyAndBounded() throws Exception {
        UUID taskId = createTask("Доступ к сверке");
        postAs(initiatorName, "/api/operator/tasks/" + taskId + "/reconciliations", null, null)
                .andExpect(status().isForbidden());
        postAs(operator, "/api/operator/tasks/" + UUID.randomUUID() + "/reconciliations", null, null)
                .andExpect(status().isNotFound());
        postAs(operator, "/api/operator/tasks/not-a-uuid/reconciliations", null, null)
                .andExpect(status().isBadRequest());
        getAs(operator, "/api/operator/reconciliations/" + UUID.randomUUID()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECONCILIATION_RUN_NOT_FOUND"));
        assertThat(DIAGNOSTICS.requested()).isEmpty();
    }

    private Map<String, Object> snapshot(UUID taskId) {
        return jdbc.queryForMap("""
                select t.status, o.status as outbox, o.attempt_count, o.updated_at,
                       (select count(*) from task_result_state r where r.task_id = t.task_id) as results,
                       (select count(*) from task_incident i where i.task_id = t.task_id) as incidents,
                       (select count(*) from task_delivery_attempt a where a.task_id = t.task_id) as attempts
                from task t join task_outbox o on o.task_id = t.task_id where t.task_id = ?""", taskId);
    }
}
