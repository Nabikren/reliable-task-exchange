package com.reliabletaskexchange.backend.web;

/** Стабильные машинные коды ошибок API (поле {@code code} в application/problem+json). */
public enum ErrorCode {
    VALIDATION_FAILED,
    MALFORMED_REQUEST,
    UNSUPPORTED_MEDIA_TYPE,
    METHOD_NOT_ALLOWED,
    NOT_FOUND,
    TASK_NOT_FOUND,
    IDEMPOTENCY_KEY_REUSED,
    REQUEST_FAILED,
    INTERNAL_ERROR
}
