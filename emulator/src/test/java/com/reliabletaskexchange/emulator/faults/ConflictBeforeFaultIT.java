package com.reliabletaskexchange.emulator.faults;

import static org.assertj.core.api.Assertions.assertThat;

import com.reliabletaskexchange.emulator.support.AbstractEmulatorIT;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.Response;
import com.reliabletaskexchange.emulator.support.EmulatorHttp.TaskPayload;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * G02-P2-001: конфликт идентичности проверяется до delivery-fault. Отклоняющий режим не маскирует {@code 409}, не
 * уменьшает {@code deliveryRemaining} и не меняет версию плана; непротиворечивый новый запрос после конфликта
 * получает всё ещё настроенный fault ровно один раз.
 */
class ConflictBeforeFaultIT extends AbstractEmulatorIT {

    @ParameterizedTest
    @CsvSource({"UNAVAILABLE, 503, SERVICE_UNAVAILABLE", "TEMPORARY_ERROR, 503, TEMPORARY_ERROR",
            "CONTENT_REJECTED, 422, CONTENT_REJECTED"})
    void businessKeyConflictIsReportedBeforeRejectingFault(String mode, int faultStatus, String faultCode) {
        TaskPayload accepted = TaskPayload.random("Конфликт ключа до " + mode);
        assertThat(http.submit(accepted).status()).isEqualTo(202);
        long version = setPlan(mode, 1);

        assertConflict(http.submit(accepted.withNewAttempt().withTaskId(UUID.randomUUID())), "BUSINESS_KEY_CONFLICT");
        assertConflict(http.submit(accepted.withNewAttempt().withTitle("Другие данные")), "BUSINESS_KEY_CONFLICT");
        assertPlanUnchanged(mode, version);

        assertFaultObservedExactlyOnce(faultStatus, faultCode);
    }

    @ParameterizedTest
    @CsvSource({"UNAVAILABLE, 503, SERVICE_UNAVAILABLE", "TEMPORARY_ERROR, 503, TEMPORARY_ERROR",
            "CONTENT_REJECTED, 422, CONTENT_REJECTED"})
    void attemptIdConflictIsReportedBeforeRejectingFault(String mode, int faultStatus, String faultCode) {
        TaskPayload accepted = TaskPayload.random("Конфликт attemptId до " + mode);
        assertThat(http.submit(accepted).status()).isEqualTo(202);
        long version = setPlan(mode, 1);

        // Тот же attemptId у другой операции и тот же attemptId с другими данными.
        assertConflict(http.submit(TaskPayload.random("Чужая операция").withAttempt(accepted.attemptId())),
                "ATTEMPT_ID_CONFLICT");
        assertConflict(http.submit(accepted.withTitle("Изменённое содержимое")), "ATTEMPT_ID_CONFLICT");
        assertPlanUnchanged(mode, version);

        assertFaultObservedExactlyOnce(faultStatus, faultCode);
    }

    private void assertFaultObservedExactlyOnce(int faultStatus, String faultCode) {
        TaskPayload fresh = TaskPayload.random("Новый непротиворечивый запрос");
        Response faulted = http.submit(fresh);
        assertThat(faulted.status()).isEqualTo(faultStatus);
        assertThat(faulted.<String>json("$.code")).isEqualTo(faultCode);
        Response plan = http.get("/api/control/fault-plan");
        assertThat(plan.<String>json("$.deliveryMode")).isEqualTo("NORMAL");
        assertThat(plan.<Integer>json("$.deliveryRemaining")).isZero();
        assertThat(http.submit(fresh.withNewAttempt()).status()).isEqualTo(202);
    }

    private static void assertConflict(Response response, String code) {
        assertThat(response.status()).isEqualTo(409);
        assertThat(response.<String>json("$.code")).isEqualTo(code);
    }

    private void assertPlanUnchanged(String mode, long version) {
        Response plan = http.get("/api/control/fault-plan");
        assertThat(plan.<String>json("$.deliveryMode")).isEqualTo(mode);
        assertThat(plan.<Integer>json("$.deliveryRemaining")).isEqualTo(1);
        assertThat(((Number) plan.json("$.version")).longValue()).isEqualTo(version);
    }

    private long setPlan(String mode, int remaining) {
        Response r = http.put("/api/control/fault-plan", FaultModesIT.plan(mode, remaining, "NORMAL", 0, 0L, null));
        assertThat(r.status()).isEqualTo(200);
        return ((Number) r.json("$.version")).longValue();
    }
}
