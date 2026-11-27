package com.reliabletaskexchange.backend.task.api;

import com.reliabletaskexchange.backend.delivery.OperatorDeliveryController;
import com.reliabletaskexchange.backend.incident.IncidentRepository;
import com.reliabletaskexchange.backend.incident.ResolutionService;
import com.reliabletaskexchange.backend.reconciliation.ReconciliationRepository;
import com.reliabletaskexchange.backend.reconciliation.ReconciliationService;
import com.reliabletaskexchange.backend.result.ResultInboxRepository;
import com.reliabletaskexchange.backend.security.CurrentUserResolver;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.task.TaskInputValidator;
import com.reliabletaskexchange.backend.task.TaskRecords.Page;
import com.reliabletaskexchange.backend.task.TaskRecords.TaskRow;
import com.reliabletaskexchange.backend.task.TaskService;
import com.reliabletaskexchange.backend.task.api.ResultViews.ConfirmedCompletionView;
import com.reliabletaskexchange.backend.task.api.ResultViews.CurrentResultView;
import com.reliabletaskexchange.backend.task.api.ResultViews.IncidentQueueItemView;
import com.reliabletaskexchange.backend.task.api.ResultViews.IncidentView;
import com.reliabletaskexchange.backend.task.api.ResultViews.MessageView;
import com.reliabletaskexchange.backend.task.api.ResultViews.OperatorResultView;
import com.reliabletaskexchange.backend.task.api.ResultViews.ReceiptView;
import com.reliabletaskexchange.backend.task.api.ResultViews.ReconciliationRunView;
import com.reliabletaskexchange.backend.task.api.ResultViews.ResolveRequest;
import com.reliabletaskexchange.backend.task.api.ResultViews.ResolveResponse;
import com.reliabletaskexchange.backend.task.api.TaskViews.PageView;
import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.ErrorCode;
import com.reliabletaskexchange.backend.web.FieldViolation;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * API оператора C05: результат задания (доставка, текущее принятое сообщение, подтверждённое исполнение, история
 * вызовов), очередь инцидентов, закрытие без результата и сверка. Только роль OPERATOR.
 */
@RestController
@RequestMapping("/api/operator")
public class OperatorResultController {

    static final int RECEIPT_HISTORY_LIMIT = 50;

    private final TaskService tasks;
    private final ResultInboxRepository results;
    private final IncidentRepository incidents;
    private final ResolutionService resolution;
    private final ReconciliationService reconciliation;
    private final ReconciliationRepository runs;
    private final CurrentUserResolver currentUser;

    public OperatorResultController(TaskService tasks, ResultInboxRepository results, IncidentRepository incidents,
            ResolutionService resolution, ReconciliationService reconciliation, ReconciliationRepository runs,
            CurrentUserResolver currentUser) {
        this.tasks = tasks;
        this.results = results;
        this.incidents = incidents;
        this.resolution = resolution;
        this.reconciliation = reconciliation;
        this.runs = runs;
        this.currentUser = currentUser;
    }

    @GetMapping("/tasks/{taskId}/result")
    @Transactional(readOnly = true)
    public OperatorResultView result(@PathVariable("taskId") String rawTaskId) {
        UUID taskId = PageParams.taskId(rawTaskId);
        TaskRow task = tasks.getForOperator(taskId).task();
        var state = results.findState(taskId);
        ConfirmedCompletionView confirmed = state.map(s -> new ConfirmedCompletionView(s.confirmedMessageId() != null,
                s.confirmedMessageId(), s.confirmedArrivalSeq(), s.confirmedAt()))
                .orElse(new ConfirmedCompletionView(false, null, null, null));
        var earliest = results.earliestArrivals(taskId);
        List<MessageView> messages = results.listMessages(taskId).stream().map(m -> MessageView.of(m, earliest))
                .toList();
        CurrentResultView current = state.flatMap(s -> results.listMessages(taskId).stream()
                        .filter(m -> m.messageId().equals(s.currentMessageId())).findFirst()
                        .map(m -> new CurrentResultView(m.messageId(), m.resultStatus(), m.externalCreatedAt(),
                                m.details(), s.currentArrivalSeq())))
                .orElse(null);
        List<ReceiptView> receipts = results.listReceiptsForTask(taskId, RECEIPT_HISTORY_LIMIT).stream()
                .map(ReceiptView::of).toList();
        return new OperatorResultView(taskId, task.businessKey(), task.businessStatus(), task.status(), confirmed,
                current, receipts.isEmpty() ? null : receipts.getFirst(), receipts, messages,
                incidents.listForTask(taskId).stream().map(IncidentView::of).toList());
    }

    /** Все вызовы callback, включая неразбираемые и с неизвестным businessKey; без сырого тела. */
    @GetMapping("/result-receipts")
    @Transactional(readOnly = true)
    public PageView<ReceiptView> receipts(@RequestParam(name = "page", required = false) String page,
            @RequestParam(name = "size", required = false) String size) {
        PageParams.Validated params = PageParams.validate(page, size);
        Page<ReceiptView> result = new Page<>(results.listReceipts(params.size(), (long) params.page() * params.size())
                .stream().map(ReceiptView::of).toList(), params.page(), params.size(), results.countReceipts());
        return PageView.of(result, r -> r);
    }

    /** Очередь внимания: открытые инциденты, старые первыми. */
    @GetMapping("/incidents")
    @Transactional(readOnly = true)
    public PageView<IncidentQueueItemView> incidents(@RequestParam(name = "page", required = false) String page,
            @RequestParam(name = "size", required = false) String size) {
        PageParams.Validated params = PageParams.validate(page, size);
        Page<IncidentQueueItemView> result = new Page<>(incidents.listOpen(params.size(),
                (long) params.page() * params.size()).stream().map(IncidentQueueItemView::of).toList(),
                params.page(), params.size(), incidents.countOpen());
        return PageView.of(result, r -> r);
    }

    /**
     * Закрыть операционный инцидент без внешнего результата. {@code 200 OK}; повтор того же действия с тем же
     * ключом — тоже {@code 200} с {@code Idempotent-Replayed: true}. Исполнение не подтверждается.
     */
    @PostMapping(path = "/tasks/{taskId}/resolve-without-result", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ResolveResponse> resolve(@PathVariable("taskId") String rawTaskId,
            @RequestHeader(name = "Idempotency-Key", required = false) String rawKey,
            @RequestBody(required = false) ResolveRequest body, Authentication authentication) {
        AuthenticatedUser operator = currentUser.resolve(authentication);
        List<FieldViolation> violations = new ArrayList<>();
        UUID taskId = null;
        try {
            taskId = UUID.fromString(rawTaskId);
        } catch (IllegalArgumentException ex) {
            violations.add(new FieldViolation("taskId", "INVALID_FORMAT", "Must be a UUID"));
        }
        String key = TaskInputValidator.validateKey(rawKey, violations);
        String reason = TaskInputValidator.validateText("reason", body == null ? null : body.reason(),
                OperatorDeliveryController.REASON_MAX_LENGTH, true, violations);
        if (!violations.isEmpty()) {
            throw ApiException.validation(violations);
        }
        ResolutionService.Result result = resolution.resolve(operator, taskId, key, reason);
        boolean replayed = result.outcome() == ResolutionService.Outcome.REPLAYED;
        return ResponseEntity.ok()
                .header("Idempotent-Replayed", Boolean.toString(replayed))
                .body(new ResolveResponse(replayed, result.taskId(), result.incidentId(), result.generation(),
                        result.previousState(), result.newState(), result.resolvedAt(), false));
    }

    /** Запустить сверку одного задания с внешним сервисом. Ничего не исправляет. */
    @PostMapping("/tasks/{taskId}/reconciliations")
    public ResponseEntity<ReconciliationRunView> reconcile(@PathVariable("taskId") String rawTaskId,
            Authentication authentication) {
        AuthenticatedUser operator = currentUser.resolve(authentication);
        UUID taskId = PageParams.taskId(rawTaskId);
        var run = reconciliation.run(operator, taskId);
        return ResponseEntity.created(URI.create("/api/operator/reconciliations/" + run.runId()))
                .body(ReconciliationRunView.of(run));
    }

    @GetMapping("/tasks/{taskId}/reconciliations")
    @Transactional(readOnly = true)
    public List<ReconciliationRunView> reconciliations(@PathVariable("taskId") String rawTaskId) {
        UUID taskId = PageParams.taskId(rawTaskId);
        tasks.getForOperator(taskId);
        return runs.listForTask(taskId, 50).stream().map(ReconciliationRunView::of).toList();
    }

    @GetMapping("/reconciliations/{runId}")
    @Transactional(readOnly = true)
    public ReconciliationRunView reconciliation(@PathVariable("runId") String rawRunId) {
        UUID runId;
        try {
            runId = UUID.fromString(rawRunId);
        } catch (IllegalArgumentException ex) {
            throw ApiException.validation(List.of(new FieldViolation("runId", "INVALID_FORMAT", "Must be a UUID")));
        }
        return runs.find(runId).map(ReconciliationRunView::of).orElseThrow(() -> new ApiException(
                HttpStatus.NOT_FOUND, ErrorCode.RECONCILIATION_RUN_NOT_FOUND, "Reconciliation run not found"));
    }
}
