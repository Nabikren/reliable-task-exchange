package com.reliabletaskexchange.backend.delivery;

import com.reliabletaskexchange.backend.delivery.DeliveryRepository.AttemptRow;
import com.reliabletaskexchange.backend.security.CurrentUserResolver;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.task.TaskInputValidator;
import com.reliabletaskexchange.backend.task.TaskService;
import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.FieldViolation;
import java.time.Instant;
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
import org.springframework.web.bind.annotation.RestController;

/** Операторские действия над доставкой: ручной повтор и история попыток. Только роль OPERATOR. */
@RestController
@RequestMapping("/api/operator/tasks/{taskId}")
public class OperatorDeliveryController {

    public static final int REASON_MAX_LENGTH = 500;
    static final String REPLAYED_HEADER = "Idempotent-Replayed";

    public record ManualRetryRequest(String reason) {
    }

    public record ManualRetryResponse(boolean replayed, UUID taskId, String previousStatus, String scheduledStatus,
            Instant scheduledAt) {
    }

    /** Безопасное представление попытки: без lease token, payload, заголовков и тела ответа. */
    public record AttemptView(UUID attemptId, int attemptNumber, String trigger, AttemptOutcome outcome,
            String workerId, Instant startedAt, Instant finishedAt, Integer httpStatus, String errorCode,
            String errorDetail) {

        static AttemptView of(AttemptRow row) {
            return new AttemptView(row.attemptId(), row.attemptNumber(), row.triggerType(), row.outcome(),
                    row.workerId(), row.startedAt(), row.finishedAt(), row.httpStatus(), row.errorCode(),
                    row.errorDetail());
        }
    }

    public record AttemptHistoryView(UUID taskId, UUID businessKey, List<AttemptView> attempts) {
    }

    private final ManualRetryService manualRetry;
    private final DeliveryRepository repository;
    private final TaskService tasks;
    private final CurrentUserResolver currentUser;

    public OperatorDeliveryController(ManualRetryService manualRetry, DeliveryRepository repository, TaskService tasks,
            CurrentUserResolver currentUser) {
        this.manualRetry = manualRetry;
        this.repository = repository;
        this.tasks = tasks;
        this.currentUser = currentUser;
    }

    /**
     * {@code 202 Accepted} — повтор запланирован (выполнит worker); {@code 200 OK} с
     * {@code Idempotent-Replayed: true} — повтор того же действия с тем же ключом.
     */
    @PostMapping(path = "/retry", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ManualRetryResponse> retry(
            @PathVariable("taskId") String rawTaskId,
            @RequestHeader(name = "Idempotency-Key", required = false) String rawKey,
            @RequestBody(required = false) ManualRetryRequest body,
            Authentication authentication) {
        AuthenticatedUser operator = currentUser.resolve(authentication);
        List<FieldViolation> violations = new ArrayList<>();
        UUID taskId = parseTaskId(rawTaskId, violations);
        String key = TaskInputValidator.validateKey(rawKey, violations);
        String reason = TaskInputValidator.validateText("reason", body == null ? null : body.reason(),
                REASON_MAX_LENGTH, true, violations);
        if (!violations.isEmpty()) {
            throw ApiException.validation(violations);
        }
        ManualRetryService.Result result = manualRetry.requestRetry(operator, taskId, key, reason);
        boolean replayed = result.outcome() == ManualRetryService.Outcome.REPLAYED;
        return ResponseEntity.status(replayed ? HttpStatus.OK : HttpStatus.ACCEPTED)
                .header(REPLAYED_HEADER, Boolean.toString(replayed))
                .body(new ManualRetryResponse(replayed, result.taskId(), result.previousStatus(), "PENDING",
                        result.scheduledAt()));
    }

    @GetMapping("/attempts")
    @Transactional(readOnly = true)
    public AttemptHistoryView attempts(@PathVariable("taskId") String rawTaskId) {
        List<FieldViolation> violations = new ArrayList<>();
        UUID taskId = parseTaskId(rawTaskId, violations);
        if (!violations.isEmpty()) {
            throw ApiException.validation(violations);
        }
        var detail = tasks.getForOperator(taskId);
        return new AttemptHistoryView(taskId, detail.task().businessKey(),
                repository.listAttempts(taskId).stream().map(AttemptView::of).toList());
    }

    private static UUID parseTaskId(String raw, List<FieldViolation> violations) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            violations.add(new FieldViolation("taskId", "INVALID_FORMAT", "Must be a UUID"));
            return null;
        }
    }
}
