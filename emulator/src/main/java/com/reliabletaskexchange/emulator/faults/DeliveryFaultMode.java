package com.reliabletaskexchange.emulator.faults;

/** Режимы обработки входящей доставки задания. */
public enum DeliveryFaultMode {
    /** Принятие, затем отдельное исполнение, корректный {@code 202}. */
    NORMAL,
    /** {@code 503 SERVICE_UNAVAILABLE} до принятия: операция и попытка не создаются. */
    UNAVAILABLE,
    /** {@code 503 TEMPORARY_ERROR} до принятия: backend повторит автоматически. */
    TEMPORARY_ERROR,
    /** {@code 422 CONTENT_REJECTED} до принятия и исполнения: backend паркует запись. */
    CONTENT_REJECTED,
    /** Принятие, синхронное фактическое исполнение в отдельной транзакции, затем ответ не отправляется. */
    LOSE_RESPONSE_AFTER_EXECUTION
}
