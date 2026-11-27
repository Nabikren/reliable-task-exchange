package com.reliabletaskexchange.backend.delivery;

/** Исход фактической попытки доставки. */
public enum AttemptOutcome {
    /** Попытка выполняется (действует lease). */
    IN_PROGRESS,
    /** Корректный {@code 202} с совпадающими businessKey и attemptId. */
    ACKNOWLEDGED,
    /** Запрос точно не исполнен либо сервис попросил повторить (connect failure, 408, 425, 429, 5xx). */
    RETRYABLE_ERROR,
    /** Запрос мог быть исполнен, но ответ не получен (timeout, reset после отправки). */
    UNKNOWN,
    /** Содержательный отказ (400, 409, 422). */
    PERMANENT_ERROR,
    /** Нарушение контракта: неожиданный статус или некорректное тело успешного ответа. */
    PROTOCOL_ERROR,
    /** Lease истекла без завершения попытки (падение процесса); исход неизвестен. */
    ABANDONED_UNKNOWN;

    public boolean retryable() {
        return this == RETRYABLE_ERROR || this == UNKNOWN;
    }

    public boolean parks() {
        return this == PERMANENT_ERROR || this == PROTOCOL_ERROR;
    }
}
