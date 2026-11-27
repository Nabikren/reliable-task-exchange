package com.reliabletaskexchange.backend.task;

import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.task.TaskRecords.AuditEventRow;
import com.reliabletaskexchange.backend.task.TaskRecords.IdempotencyRow;
import com.reliabletaskexchange.backend.task.TaskRecords.OutboxRow;
import com.reliabletaskexchange.backend.task.TaskRecords.Page;
import com.reliabletaskexchange.backend.task.TaskRecords.TaskRow;
import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Создание и чтение заданий.
 *
 * <p>Создание — одна транзакция PostgreSQL без сетевых вызовов: захват ключа идемпотентности
 * ({@code insert ... on conflict do nothing}), строка task, событие аудита {@code TASK_CREATED} и запись
 * outbox {@code PENDING}. Конкурентные запросы с одним ключом сериализует уникальный первичный ключ
 * {@code task_idempotency (initiator_id, idempotency_key)}, а не блокировка JVM.
 */
@Service
public class TaskService {

    public static final int OUTBOX_SCHEMA_VERSION = 1;

    private static final Logger log = LoggerFactory.getLogger(TaskService.class);

    public enum CreateOutcome {
        CREATED,
        REPLAYED
    }

    public record CreateResult(CreateOutcome outcome, TaskRow task) {
    }

    public record OperatorTaskDetail(TaskRow task, Optional<OutboxRow> delivery) {
    }

    private final TaskRepository repository;
    private final Clock clock;

    public TaskService(TaskRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Transactional
    public CreateResult create(AuthenticatedUser initiator, String idempotencyKey, TaskInput input) {
        String keyRef = RequestFingerprint.reference(idempotencyKey);
        String fingerprint = RequestFingerprint.compute(RequestFingerprint.CURRENT_VERSION, input);
        // PostgreSQL хранит микросекунды: усечение делает ответ создания равным последующему чтению.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UUID taskId = UUID.randomUUID();
        UUID businessKey = UUID.randomUUID();

        boolean claimed = repository.claimIdempotencyKey(initiator.id(), idempotencyKey,
                RequestFingerprint.CURRENT_VERSION, fingerprint, taskId, now);
        if (!claimed) {
            return replay(initiator, idempotencyKey, input, keyRef);
        }

        repository.insertTask(taskId, businessKey, initiator.id(), input, TaskStatus.PENDING_DELIVERY, now);
        repository.insertCreatedAudit(taskId, initiator.id(), initiator.role().name(), keyRef,
                RequestFingerprint.CURRENT_VERSION, now);
        repository.insertDeliveryOutbox(taskId, OUTBOX_SCHEMA_VERSION, now, now);

        TaskRow task = repository.findOwnTask(taskId, initiator.id()).orElseThrow();
        log.info("Task created taskId={} initiatorId={} idempotencyKeyRef={}", taskId, initiator.id(), keyRef);
        return new CreateResult(CreateOutcome.CREATED, task);
    }

    private CreateResult replay(AuthenticatedUser initiator, String idempotencyKey, TaskInput input, String keyRef) {
        // on conflict do nothing дожидается фиксации конкурирующей транзакции, поэтому запись уже видна.
        IdempotencyRow existing = repository.findIdempotency(initiator.id(), idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("Idempotency record vanished after conflict"));
        String candidate = RequestFingerprint.compute(existing.fingerprintVersion(), input);
        if (!candidate.equals(existing.fingerprint())) {
            log.info("Idempotency key reused with different payload initiatorId={} idempotencyKeyRef={}",
                    initiator.id(), keyRef);
            throw new ApiException(HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "Idempotency-Key was already used with a different request payload");
        }
        TaskRow task = repository.findOwnTask(existing.taskId(), initiator.id()).orElseThrow();
        log.info("Task create replayed taskId={} initiatorId={} idempotencyKeyRef={}", task.taskId(),
                initiator.id(), keyRef);
        return new CreateResult(CreateOutcome.REPLAYED, task);
    }

    @Transactional(readOnly = true)
    public Page<TaskRow> listOwn(AuthenticatedUser initiator, int page, int size) {
        long total = repository.countOwnTasks(initiator.id());
        List<TaskRow> items = repository.listOwnTasks(initiator.id(), size, (long) page * size);
        return new Page<>(items, page, size, total);
    }

    /** Отчёт выполненных: подтверждённые внешним COMPLETED задания инициатора. */
    @Transactional(readOnly = true)
    public Page<TaskRow> listCompleted(AuthenticatedUser initiator, int page, int size) {
        long total = repository.countCompleted(initiator.id());
        List<TaskRow> items = repository.listCompleted(initiator.id(), size, (long) page * size);
        return new Page<>(items, page, size, total);
    }

    @Transactional(readOnly = true)
    public TaskRow getOwn(AuthenticatedUser initiator, UUID taskId) {
        // Чужое задание неотличимо от несуществующего.
        return repository.findOwnTask(taskId, initiator.id()).orElseThrow(TaskService::notFound);
    }

    @Transactional(readOnly = true)
    public Page<TaskRow> listAll(int page, int size) {
        long total = repository.countAllTasks();
        List<TaskRow> items = repository.listAllTasks(size, (long) page * size);
        return new Page<>(items, page, size, total);
    }

    @Transactional(readOnly = true)
    public OperatorTaskDetail getForOperator(UUID taskId) {
        TaskRow task = repository.findTask(taskId).orElseThrow(TaskService::notFound);
        return new OperatorTaskDetail(task, repository.findOutbox(taskId));
    }

    @Transactional(readOnly = true)
    public List<AuditEventRow> auditForOperator(UUID taskId) {
        repository.findTask(taskId).orElseThrow(TaskService::notFound);
        return repository.listAudit(taskId);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, ErrorCode.TASK_NOT_FOUND, "Task not found");
    }
}
