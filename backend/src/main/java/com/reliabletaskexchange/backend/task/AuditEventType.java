package com.reliabletaskexchange.backend.task;

/** Типы событий append-only аудита задания. */
public enum AuditEventType {
    TASK_CREATED,
    DELIVERY_ATTEMPT_STARTED,
    DELIVERY_ACKNOWLEDGED,
    DELIVERY_RETRY_SCHEDULED,
    DELIVERY_PARKED,
    DELIVERY_LEASE_RECOVERED,
    MANUAL_RETRY_REQUESTED
}
