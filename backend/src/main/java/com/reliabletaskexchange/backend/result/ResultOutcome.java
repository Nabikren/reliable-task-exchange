package com.reliabletaskexchange.backend.result;

/**
 * Исход приёма одного HTTP-вызова {@code POST /api/external/results}: стабильный машинный код и HTTP-статус.
 * Все {@code 4xx} — постоянные отказы (отправитель паркует отправку); временные проблемы backend — только {@code 5xx}.
 */
public enum ResultOutcome {
    /** Новое логическое сообщение известного businessKey. */
    ACCEPTED(202),
    /** Точный повтор логического сообщения (тот же messageId и канонический отпечаток). */
    DUPLICATE(200),
    /** Тот же messageId с другим нормализованным содержимым. */
    MESSAGE_ID_CONFLICT(409),
    /** Пустое тело, неразбираемый JSON, не объект, повторяющиеся ключи, некорректный UTF-8. */
    MALFORMED_JSON(400),
    /** Тело больше предела; прочитан только предел + 1 байт. */
    PAYLOAD_TOO_LARGE(400),
    /** Отсутствующее, лишнее или некорректное поле v1. */
    INVALID_FIELD(400),
    /** {@code schemaVersion} — целое число, отличное от поддерживаемой {@code 1}. */
    SCHEMA_VERSION_UNSUPPORTED(422),
    /** Валидное сообщение, но businessKey не принадлежит ни одному заданию. */
    UNKNOWN_BUSINESS_KEY(422);

    private final int httpStatus;

    ResultOutcome(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public boolean success() {
        return httpStatus < 300;
    }
}
