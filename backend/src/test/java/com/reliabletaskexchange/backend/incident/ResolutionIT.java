package com.reliabletaskexchange.backend.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.support.AbstractResultIT;
import com.reliabletaskexchange.backend.support.ExternalServiceStub.Behavior;
import com.reliabletaskexchange.backend.user.Role;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Операторское закрытие инцидента без результата: закрывает очередь внимания, но не создаёт ложного факта
 * исполнения; поздний настоящий COMPLETED принимается; новая проблема открывает новое поколение.
 */
class ResolutionIT extends AbstractResultIT {

    private UUID parkedTask(String title) {
        UUID taskId = createTask(title);
        deliver(taskId, Behavior.status(422));
        assertThat(jdbc.queryForObject("select state from task_incident where task_id = ?", String.class, taskId))
                .isEqualTo("OPEN");
        return taskId;
    }

    @Test
    void resolveClosesIncidentWithoutConfirmingExecutionAndLateResultIsAccepted() throws Exception {
        UUID taskId = parkedTask("Закрыть без результата");
        getAs(operator, "/api/operator/incidents?size=100").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.taskId=='" + taskId + "')]").isNotEmpty());
        getAs(initiatorName, "/api/initiator/tasks/" + taskId)
                .andExpect(jsonPath("$.businessStatus").value("ACTION_REQUIRED"));

        resolve(operator, taskId, "resolve-1", "  Партнёр подтвердил вручную  ").andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.newState").value("RESOLVED_WITHOUT_RESULT"))
                .andExpect(jsonPath("$.executionConfirmed").value(false))
                .andExpect(jsonPath("$.generation").value(1));

        getAs(operator, "/api/operator/incidents?size=100")
                .andExpect(jsonPath("$.items[?(@.taskId=='" + taskId + "')]").isEmpty());
        getAs(initiatorName, "/api/initiator/tasks/" + taskId)
                .andExpect(jsonPath("$.businessStatus").value("CLOSED_WITHOUT_RESULT"))
                .andExpect(jsonPath("$.executionConfirmed").value(false));
        getAs(initiatorName, "/api/initiator/reports/completed").andExpect(jsonPath("$.totalItems").value(0));
        assertThat(count("select count(*) from task_result_state where task_id = ?", taskId)).isZero();

        Map<String, Object> audit = jdbc.queryForMap("""
                select e.actor_role, u.username, e.details ->> 'reason' as reason,
                       e.details ->> 'previousState' as previous, e.details ->> 'newState' as next,
                       e.details ->> 'actionKeyRef' as key_ref, e.details ->> 'executionConfirmed' as confirmed
                from task_audit_event e join demo_user u on u.id = e.actor_user_id
                where e.task_id = ? and e.event_type = 'INCIDENT_RESOLVED_WITHOUT_RESULT'""", taskId);
        assertThat(audit).containsEntry("actor_role", "OPERATOR").containsEntry("username", operator)
                .containsEntry("reason", "Партнёр подтвердил вручную").containsEntry("previous", "OPEN")
                .containsEntry("next", "RESOLVED_WITHOUT_RESULT").containsEntry("confirmed", "false");
        assertThat(audit.get("key_ref")).isNotEqualTo("resolve-1");

        // Поздний настоящий результат подтверждает исполнение и включает задание в отчёт.
        assertThat(callback(result(UUID.randomUUID(), businessKey(taskId), "COMPLETED", "2033-01-02T10:00:00Z",
                "Исполнено позже")).statusCode()).isEqualTo(202);
        getAs(initiatorName, "/api/initiator/tasks/" + taskId)
                .andExpect(jsonPath("$.businessStatus").value("COMPLETED"));
        getAs(initiatorName, "/api/initiator/reports/completed").andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].taskId").value(taskId.toString()))
                .andExpect(jsonPath("$.items[0].resultSummary").value("Исполнено позже"));
        resolve(operator, taskId, "resolve-2", "Ещё раз").andExpect(status().isConflict());
    }

    @Test
    void resolveIsIdempotentAndKeyReuseIsRejected() throws Exception {
        UUID taskId = parkedTask("Идемпотентность закрытия");
        String first = resolve(operator, taskId, "same-key", "Причина").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String replay = resolve(operator, taskId, "same-key", "Причина").andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.replayed").value(true)).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<Integer>read(replay, "$.incidentId")).isEqualTo(JsonPath.read(first, "$.incidentId"));
        assertThat(JsonPath.<String>read(replay, "$.resolvedAt")).isEqualTo(JsonPath.read(first, "$.resolvedAt"));

        resolve(operator, taskId, "same-key", "Другая причина").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPERATOR_ACTION_KEY_REUSED"));
        // Ключ ручного повтора не может быть переиспользован для закрытия и наоборот.
        UUID other = parkedTask("Ключ повтора");
        postAs(operator, "/api/operator/tasks/" + other + "/retry", "retry-key", "{\"reason\":\"Повтор\"}")
                .andExpect(status().isAccepted());
        resolve(operator, other, "retry-key", "Повтор").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPERATOR_ACTION_KEY_REUSED"));
        postAs(operator, "/api/operator/tasks/" + other + "/retry", "same-key", "{\"reason\":\"Причина\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("OPERATOR_ACTION_KEY_REUSED"));
        assertThat(auditTypes(taskId)).filteredOn("INCIDENT_RESOLVED_WITHOUT_RESULT"::equals).hasSize(1);
    }

    @Test
    void validationAuthorizationAndMissingIncident() throws Exception {
        UUID taskId = parkedTask("Проверки закрытия");
        resolve(initiatorName, taskId, "k", "x").andExpect(status().isForbidden());
        resolve(operator, taskId, null, "x").andExpect(status().isBadRequest());
        resolve(operator, taskId, "k-blank", "   ").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        resolve(operator, taskId, "k-long", "я".repeat(501)).andExpect(status().isBadRequest());
        resolve(operator, UUID.randomUUID(), "k-404", "x").andExpect(status().isNotFound());
        UUID noIncident = createTask("Без инцидента");
        deliverAccepted(noIncident);
        resolve(operator, noIncident, "k-none", "x").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NO_OPEN_INCIDENT"));
    }

    @Test
    void concurrentSameKeyResolutionsChangeStateOnce() throws Exception {
        UUID taskId = parkedTask("Гонка закрытия");
        ExecutorService pool = Executors.newFixedThreadPool(10);
        List<Integer> statuses = new ArrayList<>();
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return resolve(operator, taskId, "race-key", "Гонка").andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> f : futures) {
                statuses.add(f.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(statuses).containsOnly(200);
        assertThat(auditTypes(taskId)).filteredOn("INCIDENT_RESOLVED_WITHOUT_RESULT"::equals).hasSize(1);
        assertThat(count("select count(*) from task_operator_action where task_id = ?", taskId)).isEqualTo(1);
    }

    @Test
    void resolutionRacingRealCompletedNeverProducesFalseOrLostFact() throws Exception {
        for (int round = 0; round < 5; round++) {
            UUID taskId = parkedTask("Гонка с результатом " + round);
            String body = result(UUID.randomUUID(), businessKey(taskId), "COMPLETED", "2033-01-01T10:00:00Z", "Факт");
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> resolution = pool.submit(() -> {
                    start.await();
                    return resolve(operator, taskId, "race-" + taskId, "Гонка").andReturn().getResponse().getStatus();
                });
                Future<Integer> callback = pool.submit(() -> {
                    start.await();
                    return callback(body).statusCode();
                });
                start.countDown();
                int r = resolution.get(30, TimeUnit.SECONDS);
                assertThat(callback.get(30, TimeUnit.SECONDS)).isEqualTo(202);
                // Либо закрыто до результата (200), либо результат успел раньше (409) — факт всегда подтверждён,
                // и OPEN при подтверждённом исполнении не остаётся (C05R1).
                assertThat(r).isIn(200, 409);
                assertThat(count("select count(*) from task_result_state where task_id = ? and confirmed_at is not null",
                        taskId)).isEqualTo(1);
                String incident = jdbc.queryForObject("select state from task_incident where task_id = ?", String.class,
                        taskId);
                assertThat(incident).isEqualTo(r == 200 ? "RESOLVED_WITHOUT_RESULT" : "AUTO_CLOSED");
                if (r != 200) {
                    assertThat(jdbc.queryForObject("select close_code from task_incident where task_id = ?",
                            String.class, taskId)).isEqualTo("EXECUTION_CONFIRMED");
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void newProblemAfterResolutionReopensAsNewGenerationAndManualRetryStillWorks() throws Exception {
        UUID taskId = parkedTask("Переоткрытие");
        resolve(operator, taskId, "gen-1", "Закрыто").andExpect(status().isOk());

        postAs(operator, "/api/operator/tasks/" + taskId + "/retry", "retry-after-resolve", "{\"reason\":\"Снова\"}")
                .andExpect(status().isAccepted());
        postAs(operator, "/api/operator/tasks/" + taskId + "/retry", "retry-after-resolve", "{\"reason\":\"Снова\"}")
                .andExpect(status().isOk()).andExpect(header().string("Idempotent-Replayed", "true"));
        deliver(taskId, Behavior.status(409));

        List<Map<String, Object>> incidents = jdbc.queryForList(
                "select generation, state from task_incident where task_id = ? order by generation", taskId);
        assertThat(incidents).extracting(m -> m.get("generation") + ":" + m.get("state"))
                .containsExactly("1:RESOLVED_WITHOUT_RESULT", "2:OPEN");
        assertThat(auditTypes(taskId)).containsSubsequence("INCIDENT_OPENED", "INCIDENT_RESOLVED_WITHOUT_RESULT",
                "MANUAL_RETRY_REQUESTED", "INCIDENT_REOPENED");
        getAs(initiatorName, "/api/initiator/tasks/" + taskId)
                .andExpect(jsonPath("$.businessStatus").value("ACTION_REQUIRED"));

        // Успешный повтор закрывает инцидент автоматически; исполнение по-прежнему не подтверждено.
        postAs(operator, "/api/operator/tasks/" + taskId + "/retry", "retry-3", "{\"reason\":\"Ещё\"}")
                .andExpect(status().isAccepted());
        deliverAccepted(taskId);
        assertThat(jdbc.queryForObject("select state from task_incident where task_id = ? and generation = 2",
                String.class, taskId)).isEqualTo("AUTO_CLOSED");
        getAs(initiatorName, "/api/initiator/tasks/" + taskId)
                .andExpect(jsonPath("$.businessStatus").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.executionConfirmed").value(false));
    }

    @Test
    void completedReportContainsOnlyOwnConfirmedTasksWithStablePagination() throws Exception {
        String otherName = accounts.create(Role.INITIATOR);
        AuthenticatedUser other = new AuthenticatedUser(accounts.id(otherName), otherName, Role.INITIATOR);
        // Каждое задание доставляется сразу после создания: в тике worker нет посторонних записей.
        UUID resolvedOnly = parkedTask("Закрыто оператором");
        resolve(operator, resolvedOnly, "report-" + resolvedOnly, "Без результата").andExpect(status().isOk());
        List<UUID> confirmed = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            UUID t = createTask("Подтверждено " + i);
            deliverAccepted(t);
            callback(result(UUID.randomUUID(), businessKey(t), "COMPLETED", "2033-01-01T10:00:00Z", "Итог " + i));
            confirmed.add(t);
        }
        UUID acceptedOnly = createTask("Только принято");
        deliverAccepted(acceptedOnly);
        UUID startedOnly = createTask("Только STARTED");
        callback(result(UUID.randomUUID(), businessKey(startedOnly), "STARTED", "2033-01-01T10:00:00Z", "Начато"));
        UUID foreign = createTask(other, "Чужое");
        callback(result(UUID.randomUUID(), businessKey(foreign), "COMPLETED", "2033-01-01T10:00:00Z", "Чужое"));

        String page0 = getAs(initiatorName, "/api/initiator/reports/completed?size=2").andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(3)).andExpect(jsonPath("$.totalPages").value(2))
                .andReturn().getResponse().getContentAsString();
        String page1 = getAs(initiatorName, "/api/initiator/reports/completed?size=2&page=1")
                .andReturn().getResponse().getContentAsString();
        List<String> ids = new ArrayList<>(JsonPath.read(page0, "$.items[*].taskId"));
        ids.addAll(JsonPath.read(page1, "$.items[*].taskId"));
        assertThat(ids).containsExactlyInAnyOrderElementsOf(confirmed.stream().map(UUID::toString).toList())
                .doesNotHaveDuplicates();
        getAs(otherName, "/api/initiator/reports/completed").andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].taskId").value(foreign.toString()));
        getAs(initiatorName, "/api/initiator/tasks/" + foreign).andExpect(status().isNotFound());
        getAs(initiatorName, "/api/initiator/tasks/" + startedOnly)
                .andExpect(jsonPath("$.businessStatus").value("IN_PROGRESS"));
        getAs(operator, "/api/initiator/reports/completed").andExpect(status().isForbidden());
        getAs(initiatorName, "/api/initiator/reports/completed?size=0").andExpect(status().isBadRequest());
    }
}
