package com.reliabletaskexchange.backend.reconciliation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Чистое сравнение локального снимка backend с ответом diagnostics API эмулятора. Ничего не меняет.
 *
 * <p>Коды расхождений (стабильные):
 * <ul>
 *   <li>{@code EXTERNAL_OPERATION_MISSING} — внешняя операция не найдена (404);</li>
 *   <li>{@code BUSINESS_KEY_MISMATCH}, {@code TASK_ID_MISMATCH} — идентичность операции не совпадает;</li>
 *   <li>{@code ACKNOWLEDGED_ATTEMPT_MISSING_EXTERNALLY} — попытка, подтверждённая backend как принятая, отсутствует
 *       во внешней системе;</li>
 *   <li>{@code EXTERNAL_ATTEMPT_UNKNOWN_TO_BACKEND} — внешняя система приняла attemptId, которого нет в backend;</li>
 *   <li>{@code EXECUTION_COUNT_ANOMALY} — внешний executionCount больше 1;</li>
 *   <li>{@code CONFIRMED_WITHOUT_EXTERNAL_EXECUTION} — backend подтвердил исполнение, а внешняя система его не
 *       исполняла;</li>
 *   <li>{@code EXECUTED_BUT_NOT_CONFIRMED} — внешняя система исполнила операцию, backend исполнение не подтвердил;</li>
 *   <li>{@code RESULT_DISPATCH_PARKED}, {@code RESULT_DISPATCH_PENDING} — состояние отправки результата у
 *       эмулятора;</li>
 *   <li>{@code ACCEPTED_EXTERNALLY_DELIVERY_NOT_ACKNOWLEDGED} — операция принята внешней системой, а доставка в
 *       backend не подтверждена (например, потерян ответ и повтор ещё не завершён).</li>
 * </ul>
 */
public final class ReconciliationComparator {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Локальный снимок backend. */
    public record LocalSnapshot(String taskId, String businessKey, String taskStatus, String deliveryStatus,
            List<Map<String, Object>> attempts, boolean executionConfirmed, String confirmedMessageId,
            String currentResultStatus, String latestIncidentState) {

        Map<String, Object> asMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("taskId", taskId);
            map.put("businessKey", businessKey);
            map.put("taskStatus", taskStatus);
            map.put("deliveryStatus", deliveryStatus);
            map.put("attempts", attempts);
            map.put("executionConfirmed", executionConfirmed);
            map.put("confirmedMessageId", confirmedMessageId);
            map.put("currentResultStatus", currentResultStatus);
            map.put("latestIncidentState", latestIncidentState);
            return map;
        }
    }

    /** Безопасная выжимка ответа эмулятора (без деталей сообщений). */
    public record ExternalSnapshot(String businessKey, String taskId, String state, int executionCount,
            int attemptCount, List<String> attemptIds, List<String> dispatchStates, List<String> dispatchErrorCodes) {

        Map<String, Object> asMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("businessKey", businessKey);
            map.put("taskId", taskId);
            map.put("state", state);
            map.put("executionCount", executionCount);
            map.put("attemptCount", attemptCount);
            map.put("attemptIds", attemptIds);
            map.put("dispatchStates", dispatchStates);
            map.put("dispatchErrorCodes", dispatchErrorCodes);
            return map;
        }
    }

    public static final class InvalidResponse extends Exception {
        InvalidResponse(String message) {
            super(message, null, false, false);
        }
    }

    private ReconciliationComparator() {
    }

    /** Разбирает ответ diagnostics; несоответствие ожидаемой форме — {@link InvalidResponse}. */
    public static ExternalSnapshot parse(byte[] body) throws InvalidResponse {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (RuntimeException ex) {
            throw new InvalidResponse("not JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidResponse("not an object");
        }
        JsonNode op = root.get("operation");
        if (op == null || !op.isObject()) {
            throw new InvalidResponse("operation missing");
        }
        String bk = text(op, "businessKey");
        String taskId = text(op, "taskId");
        String state = text(op, "state");
        JsonNode exec = op.get("executionCount");
        JsonNode attemptCount = op.get("attemptCount");
        if (bk == null || taskId == null || state == null || exec == null || !exec.isIntegralNumber()
                || attemptCount == null || !attemptCount.isIntegralNumber()) {
            throw new InvalidResponse("operation fields missing");
        }
        List<String> attemptIds = new ArrayList<>();
        JsonNode attempts = root.get("attempts");
        if (attempts == null || !attempts.isArray()) {
            throw new InvalidResponse("attempts missing");
        }
        for (JsonNode a : attempts) {
            String id = a.isObject() ? text(a, "attemptId") : null;
            if (id == null) {
                throw new InvalidResponse("attemptId missing");
            }
            attemptIds.add(id);
        }
        // Семантически невозможные значения: отрицательные счётчики или attemptCount, не совпадающий с массивом
        // попыток (diagnostics отдаёт не более 1000 попыток).
        if (exec.intValue() < 0 || attemptCount.intValue() < 0
                || (attemptCount.intValue() <= 1000 ? attemptIds.size() != attemptCount.intValue()
                        : attemptIds.size() != 1000)) {
            throw new InvalidResponse("counts are inconsistent");
        }
        List<String> dispatchStates = new ArrayList<>();
        List<String> dispatchErrors = new ArrayList<>();
        JsonNode dispatches = root.get("dispatches");
        if (dispatches != null && dispatches.isArray()) {
            for (JsonNode d : dispatches) {
                String s = d.isObject() ? text(d, "state") : null;
                if (s == null) {
                    throw new InvalidResponse("dispatch state missing");
                }
                dispatchStates.add(s);
                String code = text(d, "lastErrorCode");
                if (code != null) {
                    dispatchErrors.add(code);
                }
            }
        }
        return new ExternalSnapshot(bk, taskId, state, exec.intValue(), attemptCount.intValue(), attemptIds,
                dispatchStates, dispatchErrors);
    }

    public static List<Map<String, Object>> compare(LocalSnapshot local, ExternalSnapshot external) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (external == null) {
            boolean acknowledged = local.attempts().stream().anyMatch(a -> "ACKNOWLEDGED".equals(a.get("outcome")));
            out.add(discrepancy("EXTERNAL_OPERATION_MISSING",
                    "The external service has no operation for this businessKey",
                    "backendAcknowledged", acknowledged, "executionConfirmed", local.executionConfirmed()));
            if (local.executionConfirmed()) {
                out.add(discrepancy("CONFIRMED_WITHOUT_EXTERNAL_EXECUTION",
                        "Backend confirmed execution but the external operation does not exist"));
            }
            return out;
        }
        if (!local.businessKey().equalsIgnoreCase(external.businessKey())) {
            out.add(discrepancy("BUSINESS_KEY_MISMATCH", "Operation identity differs",
                    "backend", local.businessKey(), "external", external.businessKey()));
        }
        if (!local.taskId().equalsIgnoreCase(external.taskId())) {
            out.add(discrepancy("TASK_ID_MISMATCH", "Task identity differs",
                    "backend", local.taskId(), "external", external.taskId()));
        }
        Set<String> externalAttempts = new LinkedHashSet<>();
        external.attemptIds().forEach(a -> externalAttempts.add(a.toLowerCase()));
        Set<String> backendAttempts = new LinkedHashSet<>();
        for (Map<String, Object> attempt : local.attempts()) {
            String id = String.valueOf(attempt.get("attemptId")).toLowerCase();
            backendAttempts.add(id);
            if ("ACKNOWLEDGED".equals(attempt.get("outcome")) && !externalAttempts.contains(id)) {
                out.add(discrepancy("ACKNOWLEDGED_ATTEMPT_MISSING_EXTERNALLY",
                        "Backend recorded the attempt as accepted, the external service does not know it",
                        "attemptId", id));
            }
        }
        for (String id : externalAttempts) {
            if (!backendAttempts.contains(id)) {
                out.add(discrepancy("EXTERNAL_ATTEMPT_UNKNOWN_TO_BACKEND",
                        "The external service accepted an attemptId that backend never sent", "attemptId", id));
            }
        }
        if (external.executionCount() > 1) {
            out.add(discrepancy("EXECUTION_COUNT_ANOMALY", "The operation was executed more than once",
                    "executionCount", external.executionCount()));
        }
        if (local.executionConfirmed() && external.executionCount() == 0) {
            out.add(discrepancy("CONFIRMED_WITHOUT_EXTERNAL_EXECUTION",
                    "Backend confirmed execution but the external service has not executed the operation"));
        }
        if (!local.executionConfirmed() && external.executionCount() > 0) {
            out.add(discrepancy("EXECUTED_BUT_NOT_CONFIRMED",
                    "The external service executed the operation but backend has no confirmed result",
                    "executionCount", external.executionCount()));
        }
        if (external.dispatchStates().contains("PARKED")) {
            out.add(discrepancy("RESULT_DISPATCH_PARKED",
                    "A result dispatch of the external service is parked and will not be retried",
                    "errorCodes", external.dispatchErrorCodes()));
        }
        if (external.dispatchStates().stream().anyMatch(s -> s.equals("PENDING") || s.equals("IN_PROGRESS"))) {
            out.add(discrepancy("RESULT_DISPATCH_PENDING", "A result dispatch of the external service is not delivered yet"));
        }
        if (!"ACKNOWLEDGED".equals(local.deliveryStatus())) {
            out.add(discrepancy("ACCEPTED_EXTERNALLY_DELIVERY_NOT_ACKNOWLEDGED",
                    "The external service accepted the operation but backend delivery is not acknowledged",
                    "deliveryStatus", local.deliveryStatus()));
        }
        return out;
    }

    private static Map<String, Object> discrepancy(String code, String detail, Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("code", code);
        map.put("detail", detail);
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }
}
