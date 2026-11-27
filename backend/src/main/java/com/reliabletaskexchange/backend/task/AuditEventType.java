package com.reliabletaskexchange.backend.task;

/** Типы событий append-only аудита задания. */
public enum AuditEventType {
    TASK_CREATED,
    DELIVERY_ATTEMPT_STARTED,
    DELIVERY_ACKNOWLEDGED,
    DELIVERY_RETRY_SCHEDULED,
    DELIVERY_PARKED,
    DELIVERY_LEASE_RECOVERED,
    MANUAL_RETRY_REQUESTED,
    /** Первое принятое (валидное) сообщение результата задания. */
    RESULT_FIRST_ACCEPTED,
    /** Последующее новое логическое сообщение результата. */
    RESULT_MESSAGE_ACCEPTED,
    /** Подтверждённое исполнение: первый валидный COMPLETED (не более одного на задание). */
    EXECUTION_CONFIRMED,
    /** Точный повтор логического сообщения: без бизнес-перехода. */
    RESULT_DUPLICATE_RECEIVED,
    /** Тот же messageId с другим содержимым: отклонён. */
    RESULT_CONFLICT_RECEIVED,
    INCIDENT_OPENED,
    /** Новая независимая проблема после закрытого инцидента — новое поколение. */
    INCIDENT_REOPENED,
    /** Инцидент закрыт автоматически: доставка принята внешней системой. */
    INCIDENT_AUTO_CLOSED,
    /** Оператор закрыл инцидент без внешнего результата; исполнение не подтверждено. */
    INCIDENT_RESOLVED_WITHOUT_RESULT,
    RECONCILIATION_RUN
}
