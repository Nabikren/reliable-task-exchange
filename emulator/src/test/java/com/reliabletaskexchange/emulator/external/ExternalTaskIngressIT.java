package com.reliabletaskexchange.emulator.external;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.emulator.support.AbstractEmulatorIT;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.Response;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.TaskPayload;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Приём по контракту v1, отдельное исполнение, повторы и конфликты — настоящий HTTP и PostgreSQL. */
class ExternalTaskIngressIT extends AbstractEmulatorIT {

    @Test
    void normalAcceptanceIsSeparateFromExecutionWhichHappensExactlyOnce() {
        TaskPayload task = TaskPayload.random("Нормальный приём");

        Response response = http.submit(task);

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.<Boolean>json("$.accepted")).isTrue();
        assertThat(response.<String>json("$.businessKey")).isEqualTo(task.businessKey().toString());
        assertThat(response.<String>json("$.attemptId")).isEqualTo(task.attemptId().toString());
        Response count = http.get("/api/diagnostics/operations/" + task.businessKey() + "/execution-count");
        assertThat(count.<String>json("$.state")).isEqualTo("ACCEPTED");
        assertThat(count.<Integer>json("$.executionCount")).isZero();
        assertThat(count.<Integer>json("$.attemptCount")).isEqualTo(1);

        assertThat(execution.executeNext()).contains(task.businessKey());
        assertThat(execution.executeNext()).isEmpty();
        assertThat(execution.executeIfAccepted(task.businessKey())).isFalse();

        Response detail = http.get("/api/diagnostics/operations/" + task.businessKey());
        assertThat(detail.status()).isEqualTo(200);
        assertThat(detail.<String>json("$.operation.state")).isEqualTo("EXECUTED");
        assertThat(detail.<Integer>json("$.operation.executionCount")).isEqualTo(1);
        assertThat(detail.<String>json("$.operation.taskId")).isEqualTo(task.taskId().toString());
        assertThat(detail.<String>json("$.operation.acceptedAt")).isNotNull();
        assertThat(detail.<String>json("$.operation.executedAt")).isNotNull();
        assertThat(detail.<List<Object>>json("$.attempts")).hasSize(1);
        assertThat(detail.<String>json("$.attempts[0].responseDisposition")).isEqualTo("ACK_SENT");
        assertThat(detail.<List<Object>>json("$.messages")).hasSize(1);
        assertThat(detail.<String>json("$.messages[0].resultStatus")).isEqualTo("COMPLETED");
        assertThat(detail.<String>json("$.dispatches[0].state")).isEqualTo("PENDING");
        assertThat(count("select count(*) from ext_execution where business_key = ?", task.businessKey())).isEqualTo(1);
    }

    @Test
    void newAttemptIdForKnownBusinessKeyIsRecordedButNotExecutedAgain() {
        TaskPayload first = TaskPayload.random("Повтор доставки");
        assertThat(http.submit(first).status()).isEqualTo(202);
        execution.executeNext();

        TaskPayload retry = first.withNewAttempt();
        Response response = http.submit(retry);

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.<String>json("$.attemptId")).isEqualTo(retry.attemptId().toString());
        execution.executeNext();
        Response detail = http.get("/api/diagnostics/operations/" + first.businessKey());
        assertThat(detail.<Integer>json("$.operation.executionCount")).isEqualTo(1);
        assertThat(detail.<List<String>>json("$.attempts[*].attemptId"))
                .containsExactly(first.attemptId().toString(), retry.attemptId().toString());
        assertThat(ingressOutcomes(first.businessKey()))
                .containsExactly("ACCEPTED_NEW_OPERATION", "ACCEPTED_NEW_ATTEMPT");
    }

    @Test
    void sameAttemptIdIsIdempotentAndConflictingReplaysAreRejected() {
        TaskPayload task = TaskPayload.random("Идемпотентность");
        assertThat(http.submit(task).status()).isEqualTo(202);

        Response replay = http.submit(task);
        assertThat(replay.status()).isEqualTo(202);
        assertThat(replay.<String>json("$.attemptId")).isEqualTo(task.attemptId().toString());

        Response sameAttemptOtherPayload = http.submit(task.withTitle("Другое"));
        assertThat(sameAttemptOtherPayload.status()).isEqualTo(409);
        assertThat(sameAttemptOtherPayload.<String>json("$.code")).isIn("ATTEMPT_ID_CONFLICT", "BUSINESS_KEY_CONFLICT");

        Response otherTaskId = http.submit(task.withNewAttempt().withTaskId(UUID.randomUUID()));
        assertThat(otherTaskId.status()).isEqualTo(409);
        assertThat(otherTaskId.<String>json("$.code")).isEqualTo("BUSINESS_KEY_CONFLICT");

        Response otherPayload = http.submit(task.withNewAttempt().withTitle("Изменённое"));
        assertThat(otherPayload.status()).isEqualTo(409);
        assertThat(otherPayload.<String>json("$.code")).isEqualTo("BUSINESS_KEY_CONFLICT");

        // attemptId уже принадлежит другой операции.
        TaskPayload foreign = TaskPayload.random("Чужая операция").withAttempt(task.attemptId());
        Response foreignAttempt = http.submit(foreign);
        assertThat(foreignAttempt.status()).isEqualTo(409);
        assertThat(foreignAttempt.<String>json("$.code")).isEqualTo("ATTEMPT_ID_CONFLICT");
        assertThat(count("select count(*) from ext_operation where business_key = ?", foreign.businessKey())).isZero();

        Map<String, Object> stored = jdbc.queryForMap("select title, task_id from ext_operation where business_key = ?",
                task.businessKey());
        assertThat(stored).containsEntry("title", "Идемпотентность").containsEntry("task_id", task.taskId());
        assertThat(count("select count(*) from ext_delivery_attempt where business_key = ?", task.businessKey()))
                .isEqualTo(1);
        assertThat(ingressOutcomes(task.businessKey())).containsExactly("ACCEPTED_NEW_OPERATION", "REPLAYED_ATTEMPT",
                "CONFLICT", "CONFLICT", "CONFLICT");
        execution.executeNext();
        assertThat(count("select count(*) from ext_execution where business_key = ?", task.businessKey())).isEqualTo(1);
    }

    @Test
    void invalidRequestsAreManagedErrorsAndDiagnosable() {
        TaskPayload task = TaskPayload.random("Невалидно");
        long eventsBefore = count("select count(*) from ext_ingress_event where outcome = 'INVALID'");

        Response malformed = http.post("/api/external/tasks", "{not json", Duration.ofSeconds(10));
        assertThat(malformed.status()).isEqualTo(400);
        assertThat(malformed.<String>json("$.code")).isEqualTo("MALFORMED_REQUEST");
        Response schema = http.post("/api/external/tasks", task.json().replace("\"schemaVersion\": 1",
                "\"schemaVersion\": 2"), Duration.ofSeconds(10));
        assertThat(schema.status()).isEqualTo(422);
        assertThat(schema.<String>json("$.code")).isEqualTo("SCHEMA_VERSION_UNSUPPORTED");
        Response badUuid = http.post("/api/external/tasks", task.json().replace(task.businessKey().toString(), "zz"),
                Duration.ofSeconds(10));
        assertThat(badUuid.status()).isEqualTo(400);
        assertThat(badUuid.<String>json("$.code")).isEqualTo("INVALID_FIELD");
        Response blank = http.submit(task.withTitle(" "));
        assertThat(blank.status()).isEqualTo(400);

        assertThat(count("select count(*) from ext_operation where business_key = ?", task.businessKey())).isZero();
        assertThat(count("select count(*) from ext_ingress_event where outcome = 'INVALID'")).isEqualTo(eventsBefore + 4);
        assertThat(count("select count(*) from ext_ingress_event where outcome = 'INVALID' and attempt_id = ?"
                + " and http_status = 422", task.attemptId())).isEqualTo(1);
    }

    @Test
    void historyTablesAreProtectedInPostgres() {
        TaskPayload task = TaskPayload.random("Неизменяемость");
        http.submit(task);
        execution.executeNext();

        assertThatThrownBy(() -> jdbc.update("update ext_delivery_attempt set response_disposition = 'RESPONSE_LOST'"
                + " where attempt_id = ?", task.attemptId())).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("delete from ext_execution where business_key = ?", task.businessKey()))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("insert into ext_execution (business_key, executed_at, executed_by)"
                + " values (?, now(), 'x')", task.businessKey())).hasMessageContaining("ext_execution_once_uk");
        assertThatThrownBy(() -> jdbc.update("delete from ext_ingress_event")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("update ext_result_message set details = 'x' where business_key = ?",
                task.businessKey())).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.execute("truncate ext_execution")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("update ext_operation set state = 'ACCEPTED' where business_key = ?",
                task.businessKey())).hasMessageContaining("ext_operation_executed_check");
    }

    @Test
    void diagnosticsArePaginatedAndSummarizeExecutions() {
        UUID taskId = UUID.randomUUID();
        TaskPayload task = TaskPayload.random("Сводка").withTaskId(taskId);
        http.submit(task);
        execution.executeNext();

        Response byTask = http.get("/api/diagnostics/execution-count?taskId=" + taskId);
        assertThat(byTask.status()).isEqualTo(200);
        assertThat(byTask.<String>json("$.businessKey")).isEqualTo(task.businessKey().toString());
        assertThat(byTask.<Integer>json("$.executionCount")).isEqualTo(1);
        Response list = http.get("/api/diagnostics/operations?size=1&taskId=" + taskId);
        assertThat(list.<Integer>json("$.totalItems")).isEqualTo(1);
        assertThat(list.<List<Object>>json("$.items")).hasSize(1);
        Response summary = http.get("/api/diagnostics/summary");
        assertThat(summary.<Integer>json("$.maxExecutionsPerBusinessKey")).isEqualTo(1);
        assertThat(((Number) summary.json("$.executions")).longValue())
                .isEqualTo(count("select count(*) from ext_execution"));
        assertThat(http.get("/api/diagnostics/operations?size=101").status()).isEqualTo(400);
        assertThat(http.get("/api/diagnostics/operations?page=-1").status()).isEqualTo(400);
        assertThat(http.get("/api/diagnostics/ingress?size=5").<List<Object>>json("$.items")).hasSizeLessThanOrEqualTo(5);
        assertThat(http.get("/api/diagnostics/operations/" + UUID.randomUUID()).status()).isEqualTo(404);
        assertThat(http.get("/api/diagnostics/operations/not-a-uuid").status()).isEqualTo(400);
        // Старый endpoint настроек совместим.
        assertThat(http.get("/api/settings").<String>json("$[0].key")).isEqualTo("instance.label");
    }

    private List<String> ingressOutcomes(UUID businessKey) {
        return jdbc.queryForList("select outcome from ext_ingress_event where business_key = ? order by event_id",
                String.class, businessKey);
    }
}
