package com.reliabletaskexchange.emulator.external;

/** Исход входящего запроса доставки (журнал {@code ext_ingress_event}). */
public enum IngressOutcome {
    /** Новый businessKey: создана операция ACCEPTED и первая принятая попытка. */
    ACCEPTED_NEW_OPERATION,
    /** Известный businessKey, новый attemptId: попытка сохранена, нового исполнения нет. */
    ACCEPTED_NEW_ATTEMPT,
    /** Повтор того же attemptId с тем же содержимым: идемпотентный {@code 202}, новых строк нет. */
    REPLAYED_ATTEMPT,
    FAULT_UNAVAILABLE,
    FAULT_TEMPORARY_ERROR,
    FAULT_CONTENT_REJECTED,
    /** Конфликт идентичности ({@code 409}). */
    CONFLICT,
    /** Неразбираемый или невалидный запрос ({@code 400}/{@code 422}). */
    INVALID
}
