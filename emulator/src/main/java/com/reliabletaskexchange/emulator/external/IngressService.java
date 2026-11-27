package com.reliabletaskexchange.emulator.external;

import com.reliabletaskexchange.emulator.external.IngressRepository.ExistingAttempt;
import com.reliabletaskexchange.emulator.external.IngressRepository.ExistingOperation;
import com.reliabletaskexchange.emulator.faults.DeliveryFaultMode;
import com.reliabletaskexchange.emulator.faults.FaultPlanRepository;
import com.reliabletaskexchange.emulator.faults.FaultPlanRepository.ResultPlan;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Приём доставки задания — одна короткая транзакция без исполнения и без сетевых вызовов:
 * расход delivery-fault, отказ до принятия либо создание/проверка операции, сохранение попытки и событие журнала.
 *
 * <p>Порядок: сначала read-only проверка идентичности (известный {@code businessKey} с другим taskId/данными,
 * известный {@code attemptId} с другим businessKey/данными — {@code 409}), и только затем расход delivery-fault.
 * Поэтому конфликт никогда не маскируется отклоняющим fault и не уменьшает {@code deliveryRemaining}; fault
 * моделирует доступность endpoint только для непротиворечивых запросов (новых и повторов).
 *
 * <p>Гонки разрешает PostgreSQL, а не JVM: после расхода отклоняющего fault (строка плана заблокирована до commit)
 * идентичность проверяется повторно; {@code insert ... on conflict do nothing} по {@code ext_operation.business_key}
 * и {@code ext_delivery_attempt.attempt_id} ждёт фиксации конкурирующей транзакции и затем видит её строку.
 * Конфликт или {@link OperationRace} откатывает транзакцию целиком — вместе с расходом fault, — поэтому последняя
 * единица fault не теряется, а повтор выдаёт корректный {@code 202} или {@code 409}.
 */
@Service
public class IngressService {

    public sealed interface Decision permits Rejected, Accepted {
    }

    /** Отказ до принятия: операция и попытка не созданы. */
    public record Rejected(int httpStatus, String code, DeliveryFaultMode mode) implements Decision {
    }

    /** Принято (или идемпотентный повтор). {@code loseResponse} — исполнить сразу и не отвечать. */
    public record Accepted(IngressOutcome outcome, boolean loseResponse) implements Decision {
    }

    /** Конфликт идентичности; транзакция приёма откатывается. */
    public static final class Conflict extends RuntimeException {
        private final String code;

        Conflict(String code, String detail) {
            super(detail);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** Конкурент только что создал ту же операцию: откат (возврат result-плана) и один повтор транзакции. */
    static final class OperationRace extends RuntimeException {
        OperationRace() {
            super("Operation was created concurrently", null, false, false);
        }
    }

    private final IngressRepository repository;
    private final FaultPlanRepository faults;
    private final Clock clock;

    public IngressService(IngressRepository repository, FaultPlanRepository faults, Clock clock) {
        this.repository = repository;
        this.faults = faults;
        this.clock = clock;
    }

    @Transactional
    public Decision process(IncomingTask task) {
        Instant now = now();
        String fingerprint = task.fingerprint();
        // Read-only precheck до расхода fault: конфликт всегда 409 и не тратит отклоняющий режим.
        checkIdentity(task, fingerprint);
        DeliveryFaultMode mode = faults.consumeDelivery(now);
        Rejected rejected = switch (mode) {
            case UNAVAILABLE -> new Rejected(503, "SERVICE_UNAVAILABLE", mode);
            case TEMPORARY_ERROR -> new Rejected(503, "TEMPORARY_ERROR", mode);
            case CONTENT_REJECTED -> new Rejected(422, "CONTENT_REJECTED", mode);
            case NORMAL, LOSE_RESPONSE_AFTER_EXECUTION -> null;
        };
        if (rejected != null) {
            // Конкурент мог создать конфликтующую операцию/попытку между precheck и расходом: повторная проверка
            // при заблокированной строке плана; конфликт откатывает и расход fault.
            checkIdentity(task, fingerprint);
            IngressOutcome outcome = switch (mode) {
                case UNAVAILABLE -> IngressOutcome.FAULT_UNAVAILABLE;
                case TEMPORARY_ERROR -> IngressOutcome.FAULT_TEMPORARY_ERROR;
                default -> IngressOutcome.FAULT_CONTENT_REJECTED;
            };
            repository.insertEvent(outcome, rejected.httpStatus(), mode.name(), task.attemptId(), task.businessKey(),
                    task.taskId(), rejected.code(), now);
            return rejected;
        }

        boolean loseResponse = mode == DeliveryFaultMode.LOSE_RESPONSE_AFTER_EXECUTION;
        boolean newOperation = false;
        Optional<ExistingOperation> existing = repository.findOperation(task.businessKey());
        if (existing.isEmpty()) {
            ResultPlan resultPlan = faults.consumeResult(now);
            newOperation = repository.insertOperation(task, fingerprint, resultPlan.mode(), resultPlan.delayMs(), now);
            if (!newOperation) {
                throw new OperationRace();
            }
        } else if (!existing.get().taskId().equals(task.taskId()) || !existing.get().fingerprint().equals(fingerprint)) {
            throw new Conflict("BUSINESS_KEY_CONFLICT",
                    "businessKey is already bound to another taskId or payload");
        }

        IngressOutcome outcome;
        if (repository.insertAttempt(task, fingerprint, loseResponse, now)) {
            outcome = newOperation ? IngressOutcome.ACCEPTED_NEW_OPERATION : IngressOutcome.ACCEPTED_NEW_ATTEMPT;
        } else {
            ExistingAttempt attempt = repository.findAttempt(task.attemptId()).orElseThrow();
            if (!attempt.businessKey().equals(task.businessKey()) || !attempt.fingerprint().equals(fingerprint)) {
                throw new Conflict("ATTEMPT_ID_CONFLICT", "attemptId was already used with different content");
            }
            outcome = IngressOutcome.REPLAYED_ATTEMPT;
        }
        // Для LOSE_RESPONSE_AFTER_EXECUTION статус 202 намеренно не будет отправлен клиенту — это видно по fault_mode.
        repository.insertEvent(outcome, 202, loseResponse ? mode.name() : null, task.attemptId(), task.businessKey(), task.taskId(),
                loseResponse ? "Response will be lost after execution" : null, now);
        return new Accepted(outcome, loseResponse);
    }

    /** Известный attemptId проверяется первым: повтор attemptId с другим содержимым — всегда ATTEMPT_ID_CONFLICT. */
    private void checkIdentity(IncomingTask task, String fingerprint) {
        Optional<ExistingAttempt> attempt = repository.findAttempt(task.attemptId());
        if (attempt.isPresent() && (!attempt.get().businessKey().equals(task.businessKey())
                || !attempt.get().fingerprint().equals(fingerprint))) {
            throw new Conflict("ATTEMPT_ID_CONFLICT", "attemptId was already used with different content");
        }
        Optional<ExistingOperation> operation = repository.findOperation(task.businessKey());
        if (operation.isPresent() && (!operation.get().taskId().equals(task.taskId())
                || !operation.get().fingerprint().equals(fingerprint))) {
            throw new Conflict("BUSINESS_KEY_CONFLICT", "businessKey is already bound to another taskId or payload");
        }
    }

    /** Журнал отказа, когда транзакция приёма откатилась (конфликт) или запрос невалиден. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRejection(IngressOutcome outcome, int status, String code, UUID attemptId, UUID businessKey,
            UUID taskId) {
        repository.insertEvent(outcome, status, null, attemptId, businessKey, taskId, code, now());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
