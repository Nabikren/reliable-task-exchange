package com.reliabletaskexchange.backend.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.backend.task.TaskInputValidator.ValidatedCreate;
import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.ErrorCode;
import com.reliabletaskexchange.backend.web.FieldViolation;
import org.junit.jupiter.api.Test;

class TaskInputValidatorTest {

    @Test
    void normalizesKeyAndFields() {
        ValidatedCreate result = TaskInputValidator.validate("  key-1 ", "  Заголовок\t", "\r\n строка 1\r\nстрока 2\r ");
        assertThat(result.idempotencyKey()).isEqualTo("key-1");
        assertThat(result.input()).isEqualTo(new TaskInput("Заголовок", "строка 1\nстрока 2"));
    }

    @Test
    void appliesUnicodeNfc() {
        String decomposed = "é"; // e + combining acute
        ValidatedCreate result = TaskInputValidator.validate("k", decomposed, decomposed);
        assertThat(result.input().title()).isEqualTo("é");
    }

    @Test
    void collectsAllViolations() {
        assertThatThrownBy(() -> TaskInputValidator.validate(null, " ", null))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(ex.violations()).extracting(FieldViolation::field, FieldViolation::code)
                            .containsExactly(
                                    org.assertj.core.groups.Tuple.tuple("Idempotency-Key", "REQUIRED"),
                                    org.assertj.core.groups.Tuple.tuple("title", "BLANK"),
                                    org.assertj.core.groups.Tuple.tuple("description", "REQUIRED"));
                });
    }

    @Test
    void enforcesLengthInCodePoints() {
        String emoji = "😀"; // две UTF-16 единицы, один code point
        TaskInputValidator.validate("k", emoji.repeat(200), emoji.repeat(4000));
        assertViolation("k", emoji.repeat(201), "D", "title", "TOO_LONG");
        assertViolation("k", "T", emoji.repeat(4001), "description", "TOO_LONG");
        TaskInputValidator.validate("k".repeat(128), "T", "D");
        assertViolation("k".repeat(129), "T", "D", "Idempotency-Key", "TOO_LONG");
    }

    @Test
    void rejectsControlAndNonAsciiCharacters() {
        assertViolation("ключ", "T", "D", "Idempotency-Key", "INVALID_CHARACTERS");
        assertViolation("k\u0001", "T", "D", "Idempotency-Key", "INVALID_CHARACTERS");
        assertViolation("k", "a\nb", "D", "title", "INVALID_CHARACTERS");
        assertViolation("k", "T", "a\u0000b", "description", "INVALID_CHARACTERS");
        assertThat(TaskInputValidator.validate("k", "T", "a\n\tb").input().description()).isEqualTo("a\n\tb");
    }

    private static void assertViolation(String key, String title, String description, String field, String code) {
        assertThatThrownBy(() -> TaskInputValidator.validate(key, title, description))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.violations())
                        .extracting(FieldViolation::field, FieldViolation::code)
                        .containsExactly(org.assertj.core.groups.Tuple.tuple(field, code)));
    }
}
