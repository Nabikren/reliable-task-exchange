package com.reliabletaskexchange.backend.reconciliation;

import com.reliabletaskexchange.backend.delivery.DeliveryRepository;
import com.reliabletaskexchange.backend.incident.IncidentRepository;
import com.reliabletaskexchange.backend.reconciliation.EmulatorDiagnosticsClient.Fetch;
import com.reliabletaskexchange.backend.reconciliation.ReconciliationComparator.ExternalSnapshot;
import com.reliabletaskexchange.backend.reconciliation.ReconciliationComparator.LocalSnapshot;
import com.reliabletaskexchange.backend.reconciliation.ReconciliationRepository.RunRow;
import com.reliabletaskexchange.backend.result.ResultInboxRepository;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.task.AuditEventType;
import com.reliabletaskexchange.backend.task.TaskRecords.TaskRow;
import com.reliabletaskexchange.backend.task.TaskRepository;
import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Сверка одного задания backend с внешним сервисом через его HTTP diagnostics API. Порядок: короткая read-only
 * транзакция локального снимка → HTTP вне транзакции (ограниченный deadline и размер тела) → сравнение →
 * короткая транзакция сохранения неизменяемого снимка и события аудита.
 *
 * <p>Локальный снимок читается в одной read-only транзакции {@code REPEATABLE READ}: в PostgreSQL все её SELECT
 * (задание, outbox, попытки, результат, инцидент) видят один MVCC-снимок, взятый первым запросом, поэтому
 * конкурентные worker/результат/оператор не дают смеси «до» и «после» (C05R1). Две системы общей распределённой
 * транзакции не имеют: внешний снимок берётся позже, отдельным HTTP-запросом.
 *
 * <p>Сверка <strong>ничего не исправляет</strong>: состояние задания, доставки, результата и инцидента не
 * меняется. Недоступность, 404 и некорректный ответ дают явный исход, а не 500 и не «совпадает».
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    private final TaskRepository tasks;
    private final DeliveryRepository delivery;
    private final ResultInboxRepository results;
    private final IncidentRepository incidents;
    private final ReconciliationRepository runs;
    private final EmulatorDiagnosticsClient client;
    private final TransactionTemplate readOnly;
    private final TransactionTemplate write;
    private final Clock clock;
    private final LocalSnapshotProbe probe;

    public ReconciliationService(TaskRepository tasks, DeliveryRepository delivery, ResultInboxRepository results,
            IncidentRepository incidents, ReconciliationRepository runs, EmulatorDiagnosticsClient client,
            TransactionTemplate transactionTemplate, Clock clock, LocalSnapshotProbe probe) {
        this.tasks = tasks;
        this.delivery = delivery;
        this.results = results;
        this.incidents = incidents;
        this.runs = runs;
        this.client = client;
        this.readOnly = new TransactionTemplate(transactionTemplate.getTransactionManager());
        this.readOnly.setReadOnly(true);
        this.readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.probe = probe;
        this.write = new TransactionTemplate(transactionTemplate.getTransactionManager());
        this.clock = clock;
    }

    public RunRow run(AuthenticatedUser operator, UUID taskId) {
        Instant started = now();
        LocalSnapshot local = readOnly.execute(status -> snapshot(taskId));
        UUID businessKey = UUID.fromString(local.businessKey());

        Fetch fetch = client.fetch(businessKey);
        String runStatus;
        String errorCode = null;
        ExternalSnapshot external = null;
        List<Map<String, Object>> discrepancies;
        switch (fetch.kind()) {
            case OK -> {
                try {
                    external = ReconciliationComparator.parse(fetch.body());
                    discrepancies = ReconciliationComparator.compare(local, external);
                    runStatus = discrepancies.isEmpty() ? "MATCHED" : "DISCREPANCIES_FOUND";
                } catch (ReconciliationComparator.InvalidResponse ex) {
                    runStatus = "EXTERNAL_UNAVAILABLE";
                    errorCode = "EXTERNAL_RESPONSE_INVALID";
                    discrepancies = List.of();
                }
            }
            case NOT_FOUND -> {
                discrepancies = ReconciliationComparator.compare(local, null);
                runStatus = "DISCREPANCIES_FOUND";
            }
            default -> {
                runStatus = "EXTERNAL_UNAVAILABLE";
                errorCode = switch (fetch.kind()) {
                    case TIMEOUT -> "EXTERNAL_TIMEOUT";
                    case TOO_LARGE -> "EXTERNAL_RESPONSE_TOO_LARGE";
                    case HTTP_ERROR -> "EXTERNAL_HTTP_ERROR";
                    case INTERRUPTED -> "EXTERNAL_INTERRUPTED";
                    default -> "EXTERNAL_CONNECTION_FAILED";
                };
                discrepancies = List.of();
            }
        }

        UUID runId = UUID.randomUUID();
        Instant finished = now();
        String finalStatus = runStatus;
        String finalError = errorCode;
        List<Map<String, Object>> found = discrepancies;
        Map<String, Object> externalMap = external == null ? null : external.asMap();
        write.executeWithoutResult(status -> {
            runs.insert(runId, taskId, businessKey, operator.id(), started, finished, finalStatus, finalError,
                    fetch.httpStatus(), local.asMap(), externalMap, found);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("runId", runId.toString());
            details.put("status", finalStatus);
            if (finalError != null) {
                details.put("errorCode", finalError);
            }
            details.put("discrepancyCodes", found.stream().map(d -> d.get("code")).toList());
            delivery.insertAudit(taskId, AuditEventType.RECONCILIATION_RUN, operator.id(), operator.role().name(),
                    details, finished);
        });
        log.info("Reconciliation run taskId={} businessKey={} runId={} status={} errorCode={} discrepancies={}",
                taskId, businessKey, runId, finalStatus, finalError,
                discrepancies.stream().map(d -> d.get("code")).toList());
        return runs.find(runId).orElseThrow();
    }

    private LocalSnapshot snapshot(UUID taskId) {
        TaskRow task = tasks.findTask(taskId).orElseThrow(
                () -> new ApiException(HttpStatus.NOT_FOUND, ErrorCode.TASK_NOT_FOUND, "Task not found"));
        probe.afterFirstRead(taskId);
        String deliveryStatus = tasks.findOutbox(taskId).map(o -> o.status().name()).orElse(null);
        List<Map<String, Object>> attempts = delivery.listAttempts(taskId).stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("attemptId", a.attemptId().toString());
            m.put("attemptNumber", a.attemptNumber());
            m.put("outcome", a.outcome().name());
            return m;
        }).toList();
        var state = results.findState(taskId);
        return new LocalSnapshot(task.taskId().toString(), task.businessKey().toString(), task.status().name(),
                deliveryStatus, attempts, state.map(s -> s.confirmedMessageId() != null).orElse(false),
                state.map(s -> s.confirmedMessageId() == null ? null : s.confirmedMessageId().toString()).orElse(null),
                state.map(ResultInboxRepository.StateRow::currentResultStatus).orElse(null),
                incidents.findLatest(taskId).map(IncidentRepository.IncidentRow::state).orElse(null));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
