package com.reliabletaskexchange.backend.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RequestFingerprintTest {

    @Test
    void isStableLowercaseSha256Hex() {
        String fp = RequestFingerprint.compute(1, new TaskInput("Заголовок", "Описание"));
        assertThat(fp).matches("[0-9a-f]{64}");
        assertThat(RequestFingerprint.compute(1, new TaskInput("Заголовок", "Описание"))).isEqualTo(fp);
    }

    @Test
    void fixedVectorGuardsCanonicalizationAgainstAccidentalChange() {
        // sha256("rte.task.create.v1\n1:a\n1:b")
        assertThat(RequestFingerprint.compute(1, new TaskInput("a", "b")))
                .isEqualTo(sha256("rte.task.create.v1\n1:a\n1:b"));
    }

    @Test
    void fieldBoundariesAreUnambiguous() {
        // Без префиксов длины "a\n1:b" + "c" и "a" + "b\n1:c" дали бы одинаковую строку.
        String first = RequestFingerprint.compute(1, new TaskInput("a", "1:b\n1:c"));
        String second = RequestFingerprint.compute(1, new TaskInput("a\n1:1:b", "c"));
        assertThat(first).isNotEqualTo(second);
        assertThat(RequestFingerprint.compute(1, new TaskInput("ab", "c")))
                .isNotEqualTo(RequestFingerprint.compute(1, new TaskInput("a", "bc")));
    }

    @Test
    void unknownVersionIsRejected() {
        assertThatThrownBy(() -> RequestFingerprint.compute(2, new TaskInput("a", "b")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void referenceDoesNotExposeValue() {
        String ref = RequestFingerprint.reference("secret-looking-key-123");
        assertThat(ref).hasSize(16).doesNotContain("secret");
    }

    private static String sha256(String value) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
