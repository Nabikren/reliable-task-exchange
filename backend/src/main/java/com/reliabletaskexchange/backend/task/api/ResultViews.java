package com.reliabletaskexchange.backend.task.api;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.reliabletaskexchange.backend.incident.IncidentRepository.IncidentRow;
import com.reliabletaskexchange.backend.incident.IncidentRepository.QueueRow;
import com.reliabletaskexchange.backend.reconciliation.ReconciliationRepository.RunRow;
import com.reliabletaskexchange.backend.result.ResultInboxRepository.MessageRow;
import com.reliabletaskexchange.backend.result.ResultInboxRepository.ReceiptRow;
import com.reliabletaskexchange.backend.task.BusinessStatus;
import com.reliabletaskexchange.backend.task.TaskRecords.TaskRow;
import com.reliabletaskexchange.backend.task.TaskStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** DTO результатов, инцидентов, отчёта и сверки (C05). Сырое тело callback не раскрывается никому. */
public final class ResultViews {

    private ResultViews() {
    }

    /** Строка отчёта выполненных: только подтверждённое внешнее исполнение. */
    public record CompletedTaskView(UUID taskId, String title, Instant confirmedAt, String resultSummary,
            Instant createdAt) {

        static CompletedTaskView of(TaskRow row) {
            return new CompletedTaskView(row.taskId(), row.title(), row.confirmedAt(), row.confirmedSummary(),
                    row.createdAt());
        }
    }

    /** Безопасное представление HTTP-вызова callback: без сырого тела. */
    public record ReceiptView(long arrivalSeq, Instant receivedAt, String outcome, int httpStatus, String errorField,
            int observedBytes, boolean bodyTruncated, Long declaredLength, String bodySha256, UUID messageId,
            UUID businessKey, UUID taskId, String resultStatus, Instant externalCreatedAt) {

        static ReceiptView of(ReceiptRow r) {
            return new ReceiptView(r.arrivalSeq(), r.receivedAt(), r.outcome(), r.httpStatus(), r.errorField(),
                    r.observedBytes(), r.bodyTruncated(), r.declaredLength(), r.bodySha256(), r.messageId(),
                    r.businessKey(), r.taskId(), r.resultStatus(), r.externalCreatedAt());
        }
    }

    /**
     * Логическое сообщение: {@code earliestArrivalSeq} — самое раннее получение (наименьший arrival_seq валидных
     * вхождений), {@code createdByArrivalSeq} — receipt, создавший строку сообщения (при обратном порядке commit
     * может быть больше).
     */
    public record MessageView(UUID messageId, String resultStatus, Instant externalCreatedAt, String details,
            long earliestArrivalSeq, long createdByArrivalSeq, Instant acceptedAt) {

        static MessageView of(MessageRow m, java.util.Map<UUID, Long> earliest) {
            return new MessageView(m.messageId(), m.resultStatus(), m.externalCreatedAt(), m.details(),
                    earliest.getOrDefault(m.messageId(), m.createdByArrivalSeq()), m.createdByArrivalSeq(),
                    m.acceptedAt());
        }
    }

    /** Подтверждённое исполнение (монотонно): только валидный внешний COMPLETED. */
    public record ConfirmedCompletionView(boolean confirmed, UUID messageId, Long arrivalSeq, Instant confirmedAt) {
    }

    /** Текущее принятое внешнее сообщение — последнее по arrival_seq среди валидных. */
    public record CurrentResultView(UUID messageId, String resultStatus, Instant externalCreatedAt, String details,
            long arrivalSeq) {
    }

    public record IncidentView(long incidentId, int generation, String state, String openReason, Instant openedAt,
            Instant closedAt, String closedBy, String closeReason, String closeCode) {

        static IncidentView of(IncidentRow i) {
            return new IncidentView(i.incidentId(), i.generation(), i.state(), i.openReason(), i.openedAt(),
                    i.closedAt(), i.closedByUsername(), i.closeReason(), i.closeCode());
        }
    }

    public record OperatorResultView(UUID taskId, UUID businessKey, BusinessStatus businessStatus,
            TaskStatus deliveryStatus, ConfirmedCompletionView confirmedCompletion, CurrentResultView currentResult,
            ReceiptView latestReceipt, List<ReceiptView> receipts, List<MessageView> messages,
            List<IncidentView> incidents) {
    }

    public record IncidentQueueItemView(long incidentId, UUID taskId, UUID businessKey, String title, int generation,
            String openReason, Instant openedAt, String deliveryStatus) {

        static IncidentQueueItemView of(QueueRow q) {
            return new IncidentQueueItemView(q.incidentId(), q.taskId(), q.businessKey(), q.title(), q.generation(),
                    q.openReason(), q.openedAt(), q.deliveryStatus());
        }
    }

    public record ResolveRequest(String reason) {
    }

    /** Итог закрытия: инцидент закрыт, исполнение по-прежнему не подтверждено. */
    public record ResolveResponse(boolean replayed, UUID taskId, long incidentId, int generation, String previousState,
            String newState, Instant resolvedAt, boolean executionConfirmed) {
    }

    public record ReconciliationRunView(UUID runId, UUID taskId, UUID businessKey, String operator, Instant startedAt,
            Instant finishedAt, String status, String errorCode, Integer externalHttpStatus,
            @JsonRawValue String discrepancies, @JsonRawValue String localSnapshot,
            @JsonRawValue String externalSnapshot) {

        static ReconciliationRunView of(RunRow r) {
            return new ReconciliationRunView(r.runId(), r.taskId(), r.businessKey(), r.operatorUsername(),
                    r.startedAt(), r.finishedAt(), r.status(), r.errorCode(), r.externalHttpStatus(),
                    r.discrepanciesJson(), r.localSnapshotJson(), r.externalSnapshotJson());
        }
    }
}
