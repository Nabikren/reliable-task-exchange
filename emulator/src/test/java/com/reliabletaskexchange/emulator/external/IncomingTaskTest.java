package com.reliabletaskexchange.emulator.external;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class IncomingTaskTest {

    private static final UUID TASK = UUID.randomUUID();
    private static final UUID BK = UUID.randomUUID();
    private static final UUID ATTEMPT = UUID.randomUUID();

    @Test
    void parsesContractV1() {
        IncomingTask task = IncomingTask.parse(body("1", TASK.toString(), BK.toString(), ATTEMPT.toString(), "T", "D")
                .replace("}", ", \"extra\": true}"));
        assertThat(task).isEqualTo(new IncomingTask(1, TASK, BK, ATTEMPT, "T", "D"));
    }

    @Test
    void classifiesInvalidInputWithStableCodes() {
        assertInvalid(null, 400, "MALFORMED_REQUEST");
        assertInvalid("   ", 400, "MALFORMED_REQUEST");
        assertInvalid("{not json", 400, "MALFORMED_REQUEST");
        assertInvalid("[1, 2]", 400, "MALFORMED_REQUEST");
        assertInvalid(body("2", TASK.toString(), BK.toString(), ATTEMPT.toString(), "T", "D"), 422,
                "SCHEMA_VERSION_UNSUPPORTED");
        assertInvalid(body("\"1\"", TASK.toString(), BK.toString(), ATTEMPT.toString(), "T", "D"), 422,
                "SCHEMA_VERSION_UNSUPPORTED");
        assertInvalid(body("null", TASK.toString(), BK.toString(), ATTEMPT.toString(), "T", "D"), 400, "INVALID_FIELD");
        assertInvalid(body("1", "not-a-uuid", BK.toString(), ATTEMPT.toString(), "T", "D"), 400, "INVALID_FIELD");
        assertInvalid(body("1", TASK.toString(), "1-1-1-1-1", ATTEMPT.toString(), "T", "D"), 400, "INVALID_FIELD");
        assertInvalid(body("1", TASK.toString(), BK.toString(), ATTEMPT.toString(), "   ", "D"), 400, "INVALID_FIELD");
        assertInvalid(body("1", TASK.toString(), BK.toString(), ATTEMPT.toString(), " T", "D"), 400, "INVALID_FIELD");
        assertInvalid(body("1", TASK.toString(), BK.toString(), ATTEMPT.toString(), "x".repeat(201), "D"), 400,
                "INVALID_FIELD");
        assertInvalid(body("1", TASK.toString(), BK.toString(), ATTEMPT.toString(), "T", "x".repeat(4001)), 400,
                "INVALID_FIELD");
        IncomingTask.parse(body("1", TASK.toString(), BK.toString(), ATTEMPT.toString(), "😀".repeat(200),
                "😀".repeat(4000)));
    }

    @Test
    void invalidRequestKeepsRecognizedIdentifiersForDiagnostics() {
        assertThatThrownBy(() -> IncomingTask.parse(body("1", TASK.toString(), BK.toString(), ATTEMPT.toString(), "",
                "D"))).isInstanceOfSatisfying(IncomingTask.Invalid.class, ex -> {
                    assertThat(ex.attemptId()).isEqualTo(ATTEMPT);
                    assertThat(ex.businessKey()).isEqualTo(BK);
                    assertThat(ex.taskId()).isEqualTo(TASK);
                });
    }

    @Test
    void fingerprintCoversTaskIdAndPayloadButNotAttemptId() {
        IncomingTask a = new IncomingTask(1, TASK, BK, ATTEMPT, "T", "D");
        assertThat(a.fingerprint()).matches("[0-9a-f]{64}");
        assertThat(new IncomingTask(1, TASK, BK, UUID.randomUUID(), "T", "D").fingerprint()).isEqualTo(a.fingerprint());
        assertThat(new IncomingTask(1, UUID.randomUUID(), BK, ATTEMPT, "T", "D").fingerprint())
                .isNotEqualTo(a.fingerprint());
        assertThat(new IncomingTask(1, TASK, BK, ATTEMPT, "TD", "").fingerprint())
                .isNotEqualTo(new IncomingTask(1, TASK, BK, ATTEMPT, "T", "D").fingerprint());
    }

    private static void assertInvalid(String body, int status, String code) {
        assertThatThrownBy(() -> IncomingTask.parse(body)).isInstanceOfSatisfying(IncomingTask.Invalid.class, ex -> {
            assertThat(ex.status()).as(String.valueOf(body)).isEqualTo(status);
            assertThat(ex.code()).isEqualTo(code);
        });
    }

    private static String body(String version, String task, String bk, String attempt, String title, String desc) {
        return "{\"schemaVersion\": " + version + ", \"taskId\": \"" + task + "\", \"businessKey\": \"" + bk
                + "\", \"attemptId\": \"" + attempt + "\", \"title\": \"" + title + "\", \"description\": \"" + desc
                + "\"}";
    }
}
