package com.reliabletaskexchange.backend.web;

/**
 * Ошибка конкретного поля запроса.
 *
 * @param field  имя поля тела ({@code title}) или заголовка ({@code Idempotency-Key}), либо параметра запроса
 * @param code   стабильный машинный код: REQUIRED, BLANK, TOO_LONG, INVALID_CHARACTERS, OUT_OF_RANGE, INVALID_FORMAT
 * @param message техническое пояснение (не текст UI)
 */
public record FieldViolation(String field, String code, String message) {
}
