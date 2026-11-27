package com.reliabletaskexchange.backend.task;

import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.FieldViolation;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

/**
 * Нормализация и проверка запроса создания задания.
 *
 * <ul>
 *   <li>{@code Idempotency-Key}: обязателен; после {@code strip()} 1..{@value #KEY_MAX_LENGTH} символов из
 *       видимого ASCII {@code 0x21..0x7E} (например, UUID).</li>
 *   <li>{@code title}: обязателен; NFC, {@code strip()}, 1..{@value #TITLE_MAX_LENGTH} code points,
 *       без управляющих символов.</li>
 *   <li>{@code description}: обязателен; NFC, CRLF/CR → LF, {@code strip()}, 1..{@value #DESCRIPTION_MAX_LENGTH}
 *       code points; из управляющих символов допустимы только перевод строки и табуляция.</li>
 * </ul>
 * Все ошибки собираются вместе, чтобы клиент получил полный список за один ответ.
 */
public final class TaskInputValidator {

    public static final String KEY_FIELD = "Idempotency-Key";
    public static final int KEY_MAX_LENGTH = 128;
    public static final int TITLE_MAX_LENGTH = 200;
    public static final int DESCRIPTION_MAX_LENGTH = 4000;

    private TaskInputValidator() {
    }

    public record ValidatedCreate(String idempotencyKey, TaskInput input) {
    }

    public static ValidatedCreate validate(String rawKey, String rawTitle, String rawDescription) {
        List<FieldViolation> violations = new ArrayList<>();
        String key = validateKey(rawKey, violations);
        String title = validateText("title", rawTitle, TITLE_MAX_LENGTH, false, violations);
        String description = validateText("description", rawDescription, DESCRIPTION_MAX_LENGTH, true, violations);
        if (!violations.isEmpty()) {
            throw ApiException.validation(violations);
        }
        return new ValidatedCreate(key, new TaskInput(title, description));
    }

    private static String validateKey(String raw, List<FieldViolation> violations) {
        if (raw == null) {
            violations.add(new FieldViolation(KEY_FIELD, "REQUIRED", "Header is required"));
            return null;
        }
        String key = raw.strip();
        if (key.isEmpty()) {
            violations.add(new FieldViolation(KEY_FIELD, "BLANK", "Header must not be blank"));
            return null;
        }
        if (key.length() > KEY_MAX_LENGTH) {
            violations.add(new FieldViolation(KEY_FIELD, "TOO_LONG", "At most " + KEY_MAX_LENGTH + " characters"));
            return null;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                violations.add(new FieldViolation(KEY_FIELD, "INVALID_CHARACTERS",
                        "Only visible ASCII characters are allowed"));
                return null;
            }
        }
        return key;
    }

    private static String validateText(String field, String raw, int maxLength, boolean multiline,
            List<FieldViolation> violations) {
        if (raw == null) {
            violations.add(new FieldViolation(field, "REQUIRED", "Field is required"));
            return null;
        }
        String value = Normalizer.normalize(raw, Normalizer.Form.NFC);
        if (multiline) {
            value = value.replace("\r\n", "\n").replace('\r', '\n');
        }
        value = value.strip();
        if (value.isEmpty()) {
            violations.add(new FieldViolation(field, "BLANK", "Field must not be blank"));
            return null;
        }
        if (value.codePointCount(0, value.length()) > maxLength) {
            violations.add(new FieldViolation(field, "TOO_LONG", "At most " + maxLength + " characters"));
            return null;
        }
        boolean invalid = value.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                && !(multiline && (cp == '\n' || cp == '\t')));
        if (invalid) {
            violations.add(new FieldViolation(field, "INVALID_CHARACTERS", "Control characters are not allowed"));
            return null;
        }
        return value;
    }
}
