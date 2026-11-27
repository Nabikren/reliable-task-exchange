package com.reliabletaskexchange.backend.task.api;

import com.reliabletaskexchange.backend.security.CurrentUserResolver;
import com.reliabletaskexchange.backend.task.TaskService;
import com.reliabletaskexchange.backend.task.api.ResultViews.CompletedTaskView;
import com.reliabletaskexchange.backend.task.api.TaskViews.PageView;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Отчёт выполненных заданий инициатора. Включает только собственные задания с подтверждённым внешним
 * {@code COMPLETED}; доставленные без результата и закрытые оператором без результата сюда не попадают.
 * Сортировка: {@code confirmedAt desc, taskId desc}.
 */
@RestController
public class InitiatorReportController {

    private final TaskService tasks;
    private final CurrentUserResolver currentUser;

    public InitiatorReportController(TaskService tasks, CurrentUserResolver currentUser) {
        this.tasks = tasks;
        this.currentUser = currentUser;
    }

    @GetMapping("/api/initiator/reports/completed")
    public PageView<CompletedTaskView> completed(@RequestParam(name = "page", required = false) String page,
            @RequestParam(name = "size", required = false) String size, Authentication authentication) {
        var initiator = currentUser.resolve(authentication);
        PageParams.Validated params = PageParams.validate(page, size);
        return PageView.of(tasks.listCompleted(initiator, params.page(), params.size()), CompletedTaskView::of);
    }
}
