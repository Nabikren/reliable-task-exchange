package com.reliabletaskexchange.emulator.faults;

import com.reliabletaskexchange.emulator.faults.FaultPlanRepository.FaultPlan;
import com.reliabletaskexchange.emulator.web.EmulatorApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Control API сценария сбоев. <strong>Только локальный демонстрационный стенд:</strong> без аутентификации,
 * доступен в Compose-сети и через host-порты стенда (порт эмулятора и frontend-proxy {@code /emulator/*}), которые
 * по умолчанию привязаны к {@code 127.0.0.1} ({@code RTE_HOST_BIND_ADDRESS}). Не production API.
 *
 * <ul>
 *   <li>{@code GET /api/control/fault-plan} — текущий план;</li>
 *   <li>{@code PUT /api/control/fault-plan} — атомарная замена всего плана; необязательный
 *       {@code expectedVersion} даёт compare-and-set ({@code 409 FAULT_PLAN_VERSION_CONFLICT});</li>
 *   <li>{@code POST /api/control/fault-plan/reset} — возврат к NORMAL.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/control/fault-plan")
public class FaultPlanController {

    static final int MAX_REMAINING = 1000;
    static final long MAX_DELAY_MS = 3_600_000;

    public record FaultPlanView(String deliveryMode, int deliveryRemaining, String resultMode, int resultRemaining,
            long resultDelayMs, long version, Instant updatedAt) {

        static FaultPlanView of(FaultPlan p) {
            return new FaultPlanView(p.deliveryMode().name(), p.deliveryRemaining(), p.resultMode().name(),
                    p.resultRemaining(), p.resultDelayMs(), p.version(), p.updatedAt());
        }
    }

    /** Новый план целиком. Для NORMAL счётчик должен быть 0 (или отсутствовать). */
    public record FaultPlanRequest(String deliveryMode, Integer deliveryRemaining, String resultMode,
            Integer resultRemaining, Long resultDelayMs, Long expectedVersion) {
    }

    private final FaultPlanRepository repository;
    private final Clock clock;

    public FaultPlanController(FaultPlanRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @GetMapping
    public FaultPlanView get() {
        return FaultPlanView.of(repository.get());
    }

    @PutMapping
    @Transactional
    public FaultPlanView replace(@RequestBody(required = false) FaultPlanRequest request) {
        if (request == null) {
            throw invalid("Request body is required");
        }
        DeliveryFaultMode delivery = parse(DeliveryFaultMode.class, request.deliveryMode(), "deliveryMode");
        ResultMode result = parse(ResultMode.class, request.resultMode(), "resultMode");
        int deliveryRemaining = remaining(delivery == DeliveryFaultMode.NORMAL, request.deliveryRemaining(),
                "deliveryRemaining");
        int resultRemaining = remaining(result == ResultMode.NORMAL, request.resultRemaining(), "resultRemaining");
        long delay = request.resultDelayMs() == null ? 0 : request.resultDelayMs();
        if (delay < 0 || delay > MAX_DELAY_MS) {
            throw invalid("resultDelayMs must be in 0.." + MAX_DELAY_MS);
        }
        FaultPlan current = repository.lockForUpdate();
        if (request.expectedVersion() != null && request.expectedVersion() != current.version()) {
            throw new EmulatorApiException(HttpStatus.CONFLICT, "FAULT_PLAN_VERSION_CONFLICT",
                    "Fault plan version is " + current.version());
        }
        return FaultPlanView.of(repository.replace(delivery, deliveryRemaining, result, resultRemaining, delay, now()));
    }

    @PostMapping("/reset")
    @Transactional
    public FaultPlanView reset() {
        repository.lockForUpdate();
        return FaultPlanView.of(repository.replace(DeliveryFaultMode.NORMAL, 0, ResultMode.NORMAL, 0, 0, now()));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw invalid(field + " is required");
        }
        try {
            return Enum.valueOf(type, raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw invalid(field + " is not a known mode");
        }
    }

    private static int remaining(boolean normal, Integer raw, String field) {
        if (normal) {
            if (raw != null && raw != 0) {
                throw invalid(field + " must be 0 for NORMAL");
            }
            return 0;
        }
        if (raw == null || raw < 1 || raw > MAX_REMAINING) {
            throw invalid(field + " must be in 1.." + MAX_REMAINING + " for a fault mode");
        }
        return raw;
    }

    private static EmulatorApiException invalid(String detail) {
        return new EmulatorApiException(HttpStatus.BAD_REQUEST, "INVALID_FAULT_PLAN", detail);
    }
}
