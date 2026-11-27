package com.reliabletaskexchange.backend.result;

/**
 * Точка наблюдения в транзакции приёма результата сразу после выдачи {@code arrival_seq} и до блокировок.
 * В приложении — no-op; интеграционный тест использует её как барьер, чтобы детерминированно получить
 * «номер выдан раньше, commit позже» для одного messageId.
 */
@FunctionalInterface
public interface ResultArrivalProbe {

    ResultArrivalProbe NONE = arrivalSeq -> { };

    void afterArrivalSeq(long arrivalSeq);
}
