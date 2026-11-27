package com.reliabletaskexchange.backend.task;

import java.time.Instant;
import java.util.UUID;

/** Строки хранилища заданий (только чтение, без JPA). */
public final class TaskRecords {

    private TaskRecords() {
    }

    /**
     * Задание вместе с проекцией результата (C05): {@code confirmedAt}/{@code confirmedSummary} — подтверждённое
     * внешнее исполнение (только валидный COMPLETED), {@code latestIncidentState} — состояние последнего
     * операционного инцидента.
     */
    public record TaskRow(UUID taskId, UUID businessKey, long initiatorId, String initiatorUsername, String title,
            String description, TaskStatus status, Instant createdAt, Instant updatedAt, Instant confirmedAt,
            String confirmedSummary, String latestIncidentState) {

        public BusinessStatus businessStatus() {
            return BusinessStatus.of(status, confirmedAt != null, latestIncidentState);
        }
    }

    public record IdempotencyRow(int fingerprintVersion, String fingerprint, UUID taskId) {
    }

    public record AuditEventRow(long eventId, UUID taskId, AuditEventType eventType, Long actorUserId,
            String actorUsername, String actorRole, Instant occurredAt, String detailsJson) {
    }

    public record OutboxRow(long outboxId, String messageType, int schemaVersion, OutboxStatus status,
            Instant availableAt, Instant createdAt, Instant updatedAt, int attemptCount, Instant lockedUntil,
            String lastErrorCode, String lastErrorDetail, Instant acknowledgedAt) {
    }

    public record Page<T>(java.util.List<T> items, int page, int size, long totalItems) {

        public int totalPages() {
            return size == 0 ? 0 : (int) ((totalItems + size - 1) / size);
        }
    }
}
