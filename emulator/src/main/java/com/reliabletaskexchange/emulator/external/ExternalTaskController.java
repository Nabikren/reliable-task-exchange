package com.reliabletaskexchange.emulator.external;

import com.reliabletaskexchange.emulator.config.EmulatorProperties;
import com.reliabletaskexchange.emulator.execution.ExecutionService;
import com.reliabletaskexchange.emulator.external.IngressService.Accepted;
import com.reliabletaskexchange.emulator.external.IngressService.Decision;
import com.reliabletaskexchange.emulator.external.IngressService.Rejected;
import com.reliabletaskexchange.emulator.web.ApiExceptionHandler;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

/**
 * Контракт внешнего сервиса v1 ({@code docs/external-api.md}): {@code POST /api/external/tasks}.
 *
 * <p>HTTP-попытка, принятие и фактическое исполнение — разные события: успешный {@code 202} подтверждает только
 * принятие; исполнение выполняет отдельный исполнитель в своей транзакции. Исключение — режим
 * LOSE_RESPONSE_AFTER_EXECUTION: после фиксации принятия операция исполняется (отдельной транзакцией) прямо в
 * обработчике, а ответ не отправляется — запрос удерживается до {@code rte.emulator.lose-response-hold}, поэтому
 * клиент наблюдает настоящий таймаут без ACK. Служебных заголовков-подсказок нет.
 */
@RestController
public class ExternalTaskController {

    private static final Logger log = LoggerFactory.getLogger(ExternalTaskController.class);

    private final IngressService ingress;
    private final ExecutionService execution;
    private final EmulatorProperties properties;

    public ExternalTaskController(IngressService ingress, ExecutionService execution, EmulatorProperties properties) {
        this.ingress = ingress;
        this.execution = execution;
        this.properties = properties;
    }

    @PostMapping(path = "/api/external/tasks", consumes = MediaType.ALL_VALUE)
    public DeferredResult<ResponseEntity<?>> accept(@RequestBody(required = false) String body) {
        DeferredResult<ResponseEntity<?>> result = new DeferredResult<>(properties.loseResponseHold().toMillis());
        IncomingTask task;
        try {
            task = IncomingTask.parse(body);
        } catch (IncomingTask.Invalid ex) {
            ingress.recordRejection(IngressOutcome.INVALID, ex.status(), ex.code(), ex.attemptId(), ex.businessKey(),
                    ex.taskId());
            result.setResult(error(HttpStatus.valueOf(ex.status()), ex.code(), ex.getMessage()));
            return result;
        }

        Decision decision;
        try {
            decision = processWithRaceRetry(task);
        } catch (IngressService.Conflict ex) {
            ingress.recordRejection(IngressOutcome.CONFLICT, 409, ex.code(), task.attemptId(), task.businessKey(),
                    task.taskId());
            result.setResult(error(HttpStatus.CONFLICT, ex.code(), ex.getMessage()));
            return result;
        }

        if (decision instanceof Rejected rejected) {
            result.setResult(error(HttpStatus.valueOf(rejected.httpStatus()), rejected.code(),
                    "Fault mode " + rejected.mode() + " rejected the request before acceptance"));
            return result;
        }
        Accepted accepted = (Accepted) decision;
        if (accepted.loseResponse()) {
            // Принятие уже зафиксировано; фактическое исполнение — отдельная транзакция. Затем ответ теряется.
            execution.executeIfAccepted(task.businessKey());
            log.info("Response intentionally withheld after execution businessKey={} attemptId={}",
                    task.businessKey(), task.attemptId());
            result.onTimeout(() -> result.setErrorResult(
                    error(HttpStatus.SERVICE_UNAVAILABLE, "RESPONSE_WITHHELD", "Response was withheld")));
            return result;
        }
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("accepted", true);
        ack.put("businessKey", task.businessKey().toString());
        ack.put("attemptId", task.attemptId().toString());
        result.setResult(ResponseEntity.status(HttpStatus.ACCEPTED).contentType(MediaType.APPLICATION_JSON).body(ack));
        return result;
    }

    private Decision processWithRaceRetry(IncomingTask task) {
        try {
            return ingress.process(task);
        } catch (IngressService.OperationRace race) {
            // Конкурент создал операцию между проверкой и вставкой: повтор видит её как существующую.
            return ingress.process(task);
        }
    }

    private static ResponseEntity<?> error(HttpStatus status, String code, String detail) {
        return ResponseEntity.status(status).body(ApiExceptionHandler.problem(status, code, detail));
    }
}
