package com.reliabletaskexchange.backend.task.api;

import com.reliabletaskexchange.backend.task.TaskService;
import com.reliabletaskexchange.backend.task.TaskService.OperatorTaskDetail;
import com.reliabletaskexchange.backend.task.api.TaskViews.AuditEventView;
import com.reliabletaskexchange.backend.task.api.TaskViews.AuditTrailView;
import com.reliabletaskexchange.backend.task.api.TaskViews.DeliveryView;
import com.reliabletaskexchange.backend.task.api.TaskViews.OperatorTaskDetailView;
import com.reliabletaskexchange.backend.task.api.TaskViews.OperatorTaskView;
import com.reliabletaskexchange.backend.task.api.TaskViews.PageView;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read-only представление оператора: все задания, состояние будущей доставки и аудит. */
@RestController
@RequestMapping("/api/operator/tasks")
public class OperatorTaskController {

    private final TaskService tasks;

    public OperatorTaskController(TaskService tasks) {
        this.tasks = tasks;
    }

    @GetMapping
    public PageView<OperatorTaskView> list(
            @RequestParam(name = "page", required = false) String page,
            @RequestParam(name = "size", required = false) String size) {
        PageParams.Validated params = PageParams.validate(page, size);
        return PageView.of(tasks.listAll(params.page(), params.size()), OperatorTaskView::of);
    }

    @GetMapping("/{taskId}")
    public OperatorTaskDetailView get(@PathVariable("taskId") String taskId) {
        OperatorTaskDetail detail = tasks.getForOperator(PageParams.taskId(taskId));
        return new OperatorTaskDetailView(OperatorTaskView.of(detail.task()),
                detail.delivery().map(DeliveryView::of).orElse(null));
    }

    @GetMapping("/{taskId}/audit")
    public AuditTrailView audit(@PathVariable("taskId") String taskId) {
        UUID id = PageParams.taskId(taskId);
        return new AuditTrailView(id, tasks.auditForOperator(id).stream().map(AuditEventView::of).toList());
    }
}
