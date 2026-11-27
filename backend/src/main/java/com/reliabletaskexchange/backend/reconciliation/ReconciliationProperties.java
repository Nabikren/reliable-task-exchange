package com.reliabletaskexchange.backend.reconciliation;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Настройки сверки с внешним сервисом ({@code rte.reconciliation.*}). Backend читает только HTTP diagnostics API
 * эмулятора и не имеет доступа к его БД.
 *
 * @param emulatorBaseUrl  базовый URL diagnostics API, без учётных данных
 * @param connectTimeout   таймаут соединения
 * @param requestTimeout   таймаут ответа; весь обмен ограничен connect + request
 * @param maxResponseBytes предел тела ответа diagnostics
 */
@ConfigurationProperties(prefix = "rte.reconciliation")
public record ReconciliationProperties(
        @DefaultValue("http://localhost:8081") URI emulatorBaseUrl,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("5s") Duration requestTimeout,
        @DefaultValue("262144") int maxResponseBytes) {

    public ReconciliationProperties {
        if (emulatorBaseUrl == null || emulatorBaseUrl.getScheme() == null
                || !(emulatorBaseUrl.getScheme().equals("http") || emulatorBaseUrl.getScheme().equals("https"))
                || emulatorBaseUrl.getUserInfo() != null) {
            throw new IllegalArgumentException(
                    "rte.reconciliation.emulator-base-url must be an http(s) URL without credentials");
        }
        if (connectTimeout.isNegative() || connectTimeout.isZero() || requestTimeout.isNegative()
                || requestTimeout.isZero()) {
            throw new IllegalArgumentException("rte.reconciliation timeouts must be positive");
        }
        if (maxResponseBytes < 1024 || maxResponseBytes > 4 * 1024 * 1024) {
            throw new IllegalArgumentException("rte.reconciliation.max-response-bytes must be in 1024..4194304");
        }
    }

    public Duration exchangeDeadline() {
        return connectTimeout.plus(requestTimeout);
    }

    public URI operationUri(java.util.UUID businessKey) {
        String base = emulatorBaseUrl.toString();
        return URI.create((base.endsWith("/") ? base.substring(0, base.length() - 1) : base)
                + "/api/diagnostics/operations/" + businessKey);
    }
}
