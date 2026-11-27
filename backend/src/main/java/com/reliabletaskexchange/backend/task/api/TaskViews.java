package com.reliabletaskexchange.backend.task.api;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.reliabletaskexchange.backend.task.AuditEventType;
import com.reliabletaskexchange.backend.task.BusinessStatus;
import com.reliabletaskexchange.backend.task.OutboxStatus;
import com.reliabletaskexchange.backend.task.TaskRecords.AuditEventRow;
import com.reliabletaskexchange.backend.task.TaskRecords.OutboxRow;
import com.reliabletaskexchange.backend.task.TaskRecords.Page;
import com.reliabletaskexchange.backend.task.TaskRecords.TaskRow;
import com.reliabletaskexchange.backend.task.TaskStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** DTO публичного API заданий. Значения enum — машинные коды. */
public final class TaskViews {

    private TaskViews() {
    }

    /** Тело запроса создания. Владелец задания никогда не берётся из тела: лишние поля игнорируются. */
    public record CreateTaskRequest(String title, String description) {
    }

    /**
     * Представление инициатора: без технических деталей интеграции. {@code status} — состояние доставки (C03),
     * {@code businessStatus} — простой бизнес-исход (C05); {@code COMPLETED} только при подтверждённом результате.
     */
    public record InitiatorTaskView(UUID taskId, String title, String description, TaskStatus status,
            BusinessStatus businessStatus, boolean executionConfirmed, Instant confirmedAt, String resultSummary,
            Instant createdAt, Instant updatedAt) {

        static InitiatorTaskView of(TaskRow row) {
            return new InitiatorTaskView(row.taskId(), row.title(), row.description(), row.status(),
                    row.businessStatus(), row.confirmedAt() != null, row.confirmedAt(), row.confirmedSummary(),
                    row.createdAt(), row.updatedAt());
        }
    }

    /** Результат создания: {@code replayed=true}, если ответ — повтор уже обработанного запроса. */
    public record CreateTaskResponse(boolean replayed, InitiatorTaskView task) {
    }

    public record UserRef(long id, String username) {
    }

    public record OperatorTaskView(UUID taskId, UUID businessKey, UserRef initiator, String title,
            String description, TaskStatus status, BusinessStatus businessStatus, boolean executionConfirmed,
            Instant confirmedAt, String latestIncidentState, Instant createdAt, Instant updatedAt) {

        static OperatorTaskView of(TaskRow row) {
            return new OperatorTaskView(row.taskId(), row.businessKey(),
                    new UserRef(row.initiatorId(), row.initiatorUsername()), row.title(), row.description(),
                    row.status(), row.businessStatus(), row.confirmedAt() != null, row.confirmedAt(),
                    row.latestIncidentState(), row.createdAt(), row.updatedAt());
        }
    }

    /** Состояние outbox для оператора. Lease token и payload не раскрываются. */
    public record DeliveryView(long outboxId, String messageType, int schemaVersion, OutboxStatus status,
            Instant availableAt, int attemptCount, Instant lockedUntil, String lastErrorCode, String lastErrorDetail,
            Instant acknowledgedAt, Instant createdAt, Instant updatedAt) {

        static DeliveryView of(OutboxRow row) {
            return new DeliveryView(row.outboxId(), row.messageType(), row.schemaVersion(), row.status(),
                    row.availableAt(), row.attemptCount(), row.lockedUntil(), row.lastErrorCode(),
                    row.lastErrorDetail(), row.acknowledgedAt(), row.createdAt(), row.updatedAt());
        }
    }

    public record OperatorTaskDetailView(OperatorTaskView task, DeliveryView delivery) {
    }

    public record ActorView(Long userId, String username, String role) {
    }

    public record AuditEventView(long eventId, AuditEventType eventType, ActorView actor, Instant occurredAt,
            @JsonRawValue String details) {

        static AuditEventView of(AuditEventRow row) {
            return new AuditEventView(row.eventId(), row.eventType(),
                    new ActorView(row.actorUserId(), row.actorUsername(), row.actorRole()), row.occurredAt(),
                    row.detailsJson());
        }
    }

    public record AuditTrailView(UUID taskId, List<AuditEventView> events) {
    }

    public record PageView<T>(List<T> items, int page, int size, long totalItems, int totalPages) {

        static <R, T> PageView<T> of(Page<R> page, Function<R, T> mapper) {
            return new PageView<>(page.items().stream().map(mapper).toList(), page.page(), page.size(),
                    page.totalItems(), page.totalPages());
        }
    }
}
