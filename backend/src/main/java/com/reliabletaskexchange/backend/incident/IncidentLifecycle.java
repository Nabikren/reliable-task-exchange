package com.reliabletaskexchange.backend.incident;

import com.reliabletaskexchange.backend.delivery.DeliveryRepository;
import com.reliabletaskexchange.backend.incident.IncidentRepository.IncidentRow;
import com.reliabletaskexchange.backend.task.AuditEventType;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Автоматическое открытие и закрытие инцидентов по событиям доставки. Вызывается внутри транзакции завершения
 * попытки, когда строка outbox уже заблокирована (порядок блокировок: outbox → инцидент).
 *
 * <p>Новая запаркованная доставка после закрытого инцидента открывает новое поколение и пишет
 * {@code INCIDENT_REOPENED}: прежнее решение оператора не скрывает новую проблему.
 */
@Component
public class IncidentLifecycle {

    public static final String REASON_DELIVERY_PARKED = "DELIVERY_PARKED";
    private static final Logger log = LoggerFactory.getLogger(IncidentLifecycle.class);
    private static final String SYSTEM = "SYSTEM";

    private final IncidentRepository incidents;
    private final DeliveryRepository audit;

    public IncidentLifecycle(IncidentRepository incidents, DeliveryRepository audit) {
        this.incidents = incidents;
        this.audit = audit;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void onDeliveryParked(UUID taskId, Instant now) {
        if (incidents.findOpenForUpdate(taskId).isPresent()) {
            return; // проблема уже в очереди внимания
        }
        Optional<IncidentRow> previous = incidents.findLatest(taskId);
        int generation = previous.map(p -> p.generation() + 1).orElse(1);
        long id = incidents.insertOpen(taskId, generation, REASON_DELIVERY_PARKED, now);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("incidentId", id);
        details.put("generation", generation);
        details.put("openReason", REASON_DELIVERY_PARKED);
        previous.ifPresent(p -> {
            details.put("previousIncidentId", p.incidentId());
            details.put("previousState", p.state());
        });
        audit.insertAudit(taskId, previous.isEmpty() ? AuditEventType.INCIDENT_OPENED : AuditEventType.INCIDENT_REOPENED,
                null, SYSTEM, details, now);
        log.info("Incident opened taskId={} incidentId={} generation={} reason={}", taskId, id, generation,
                REASON_DELIVERY_PARKED);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void onDeliveryAcknowledged(UUID taskId, Instant now) {
        incidents.findOpenForUpdate(taskId).ifPresent(open -> {
            if (incidents.close(open.incidentId(), "AUTO_CLOSED", null, null, "DELIVERY_ACCEPTED", now)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("incidentId", open.incidentId());
                details.put("generation", open.generation());
                details.put("previousState", "OPEN");
                details.put("newState", "AUTO_CLOSED");
                details.put("closeCode", "DELIVERY_ACCEPTED");
                audit.insertAudit(taskId, AuditEventType.INCIDENT_AUTO_CLOSED, null, SYSTEM, details, now);
                log.info("Incident auto-closed taskId={} incidentId={} closeCode=DELIVERY_ACCEPTED", taskId,
                        open.incidentId());
            }
        });
    }
}
