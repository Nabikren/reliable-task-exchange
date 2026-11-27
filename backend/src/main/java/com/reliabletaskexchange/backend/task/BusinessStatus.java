package com.reliabletaskexchange.backend.task;

/**
 * Простой бизнес-исход задания для инициатора (C05). Вычисляется из трёх независимых источников: подтверждённого
 * результата, операционного инцидента и состояния доставки. Только {@link #COMPLETED} означает подтверждённое
 * внешнее исполнение.
 */
public enum BusinessStatus {
    /** Задание в работе: доставляется, принято внешней системой или ожидает результата. */
    IN_PROGRESS,
    /** Есть открытая проблема, которую разбирает оператор. */
    ACTION_REQUIRED,
    /** Внешняя система прислала валидный {@code COMPLETED}: исполнение подтверждено. */
    COMPLETED,
    /** Оператор закрыл проблему без внешнего результата. Это не подтверждение исполнения. */
    CLOSED_WITHOUT_RESULT;

    public static BusinessStatus of(TaskStatus delivery, boolean confirmed, String latestIncidentState) {
        if (confirmed) {
            return COMPLETED;
        }
        if ("OPEN".equals(latestIncidentState)) {
            return ACTION_REQUIRED;
        }
        if ("RESOLVED_WITHOUT_RESULT".equals(latestIncidentState)) {
            return CLOSED_WITHOUT_RESULT;
        }
        return delivery == TaskStatus.DELIVERY_PROBLEM ? ACTION_REQUIRED : IN_PROGRESS;
    }
}
