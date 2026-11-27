package com.reliabletaskexchange.backend.task.api;

import com.reliabletaskexchange.backend.security.CurrentUserResolver;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.task.TaskInputValidator;
import com.reliabletaskexchange.backend.task.TaskInputValidator.ValidatedCreate;
import com.reliabletaskexchange.backend.task.TaskService;
import com.reliabletaskexchange.backend.task.TaskService.CreateOutcome;
import com.reliabletaskexchange.backend.task.TaskService.CreateResult;
import com.reliabletaskexchange.backend.task.api.TaskViews.CreateTaskRequest;
import com.reliabletaskexchange.backend.task.api.TaskViews.CreateTaskResponse;
import com.reliabletaskexchange.backend.task.api.TaskViews.InitiatorTaskView;
import com.reliabletaskexchange.backend.task.api.TaskViews.PageView;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/** API инициатора: создание и чтение только собственных заданий. */
@RestController
@RequestMapping("/api/initiator/tasks")
public class InitiatorTaskController {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final TaskService tasks;
    private final CurrentUserResolver currentUser;

    public InitiatorTaskController(TaskService tasks, CurrentUserResolver currentUser) {
        this.tasks = tasks;
        this.currentUser = currentUser;
    }

    /**
     * {@code 201 Created} для нового задания, {@code 200 OK} для повтора с тем же ключом и тем же содержимым.
     * В обоих случаях — заголовки {@code Location} и {@code Idempotent-Replayed} и поле {@code replayed}.
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CreateTaskResponse> create(
            @RequestHeader(name = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) CreateTaskRequest body,
            Authentication authentication) {
        AuthenticatedUser initiator = currentUser.resolve(authentication);
        ValidatedCreate request = TaskInputValidator.validate(idempotencyKey,
                body == null ? null : body.title(), body == null ? null : body.description());

        CreateResult result = tasks.create(initiator, request.idempotencyKey(), request.input());
        boolean replayed = result.outcome() == CreateOutcome.REPLAYED;
        URI location = ServletUriComponentsBuilder.fromCurrentContextPath()
                .path("/api/initiator/tasks/{taskId}")
                .buildAndExpand(result.task().taskId())
                .toUri();
        return ResponseEntity.status(replayed ? HttpStatus.OK : HttpStatus.CREATED)
                .location(location)
                .header(REPLAYED_HEADER, Boolean.toString(replayed))
                .body(new CreateTaskResponse(replayed, InitiatorTaskView.of(result.task())));
    }

    @GetMapping
    public PageView<InitiatorTaskView> list(
            @RequestParam(name = "page", required = false) String page,
            @RequestParam(name = "size", required = false) String size,
            Authentication authentication) {
        AuthenticatedUser initiator = currentUser.resolve(authentication);
        PageParams.Validated params = PageParams.validate(page, size);
        return PageView.of(tasks.listOwn(initiator, params.page(), params.size()), InitiatorTaskView::of);
    }

    @GetMapping("/{taskId}")
    public InitiatorTaskView get(@PathVariable("taskId") String taskId, Authentication authentication) {
        AuthenticatedUser initiator = currentUser.resolve(authentication);
        return InitiatorTaskView.of(tasks.getOwn(initiator, PageParams.taskId(taskId)));
    }
}
