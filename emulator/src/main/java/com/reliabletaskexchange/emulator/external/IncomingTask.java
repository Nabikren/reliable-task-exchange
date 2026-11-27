package com.reliabletaskexchange.emulator.external;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Разобранный и проверенный запрос контракта v1 {@code POST /api/external/tasks}. Ошибка разбора или
 * валидации — {@link Invalid} со стабильным кодом и HTTP-статусом ({@code 400}/{@code 422}), но не {@code 500}.
 */
public record IncomingTask(int schemaVersion, UUID taskId, UUID businessKey, UUID attemptId, String title,
        String description) {

    public static final int SCHEMA_VERSION = 1;
    static final int TITLE_MAX = 200;
    static final int DESCRIPTION_MAX = 4000;

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    /** Сырые поля тела; типы — строки, чтобы ошибки UUID классифицировались явно. */
    record Raw(Object schemaVersion, String taskId, String businessKey, String attemptId, String title,
            String description) {
    }

    /** Отказ разбора/валидации. Частично распознанные идентификаторы сохраняются для диагностики. */
    public static final class Invalid extends RuntimeException {
        private final int status;
        private final String code;
        private final UUID attemptId;
        private final UUID businessKey;
        private final UUID taskId;

        Invalid(int status, String code, String detail, UUID attemptId, UUID businessKey, UUID taskId) {
            super(detail);
            this.status = status;
            this.code = code;
            this.attemptId = attemptId;
            this.businessKey = businessKey;
            this.taskId = taskId;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }

        public UUID attemptId() {
            return attemptId;
        }

        public UUID businessKey() {
            return businessKey;
        }

        public UUID taskId() {
            return taskId;
        }
    }

    public static IncomingTask parse(String body) {
        if (body == null || body.isBlank()) {
            throw new Invalid(400, "MALFORMED_REQUEST", "Request body is required", null, null, null);
        }
        Raw raw;
        try {
            raw = JSON.readValue(body, Raw.class);
        } catch (RuntimeException ex) {
            throw new Invalid(400, "MALFORMED_REQUEST", "Request body is not a JSON object of the contract", null,
                    null, null);
        }
        if (raw == null) {
            throw new Invalid(400, "MALFORMED_REQUEST", "Request body is not a JSON object of the contract", null,
                    null, null);
        }
        UUID attemptId = uuidOrNull(raw.attemptId());
        UUID businessKey = uuidOrNull(raw.businessKey());
        UUID taskId = uuidOrNull(raw.taskId());
        if (raw.schemaVersion() == null) {
            throw new Invalid(400, "INVALID_FIELD", "schemaVersion is required", attemptId, businessKey, taskId);
        }
        if (!(raw.schemaVersion() instanceof Number n) || n.doubleValue() != SCHEMA_VERSION) {
            throw new Invalid(422, "SCHEMA_VERSION_UNSUPPORTED", "Only schemaVersion 1 is supported", attemptId,
                    businessKey, taskId);
        }
        requireUuid(raw.taskId(), taskId, "taskId", attemptId, businessKey, taskId);
        requireUuid(raw.businessKey(), businessKey, "businessKey", attemptId, businessKey, taskId);
        requireUuid(raw.attemptId(), attemptId, "attemptId", attemptId, businessKey, taskId);
        requireText(raw.title(), "title", TITLE_MAX, attemptId, businessKey, taskId);
        requireText(raw.description(), "description", DESCRIPTION_MAX, attemptId, businessKey, taskId);
        return new IncomingTask(SCHEMA_VERSION, taskId, businessKey, attemptId, raw.title(), raw.description());
    }

    /** SHA-256 канонизации бизнес-данных: версия схемы, taskId и поля с префиксами длины. */
    public String fingerprint() {
        String canonical = "rte.emulator.task.v1\n" + schemaVersion + "\n" + taskId + "\n"
                + title.codePointCount(0, title.length()) + ":" + title + "\n"
                + description.codePointCount(0, description.length()) + ":" + description;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static UUID uuidOrNull(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            UUID parsed = UUID.fromString(raw);
            return parsed.toString().equals(raw.toLowerCase(java.util.Locale.ROOT)) ? parsed : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static void requireUuid(String raw, UUID parsed, String field, UUID attemptId, UUID businessKey,
            UUID taskId) {
        if (parsed == null) {
            throw new Invalid(400, "INVALID_FIELD", field + (raw == null ? " is required" : " must be a UUID"),
                    attemptId, businessKey, taskId);
        }
    }

    private static void requireText(String value, String field, int max, UUID attemptId, UUID businessKey,
            UUID taskId) {
        if (value == null || value.isBlank()) {
            throw new Invalid(400, "INVALID_FIELD", field + " must not be blank", attemptId, businessKey, taskId);
        }
        if (value.codePointCount(0, value.length()) > max) {
            throw new Invalid(400, "INVALID_FIELD", field + " must be at most " + max + " characters", attemptId,
                    businessKey, taskId);
        }
        if (!value.equals(value.strip()) || value.indexOf('\u0000') >= 0) {
            throw new Invalid(400, "INVALID_FIELD", field + " must be normalized (no surrounding whitespace)",
                    attemptId, businessKey, taskId);
        }
    }
}
