package com.reliabletaskexchange.backend.task;

/** Состояние записи outbox. */
public enum OutboxStatus {
    /** Ожидает {@code available_at}; готова к захвату worker. */
    PENDING,
    /** Захвачена worker: действует lease (token, owner, deadline). */
    IN_PROGRESS,
    /** Внешний сервис подтвердил приём; автоматически не переотправляется. */
    ACKNOWLEDGED,
    /** Постоянная или протокольная проблема; повтор только вручную оператором. */
    PARKED
}
