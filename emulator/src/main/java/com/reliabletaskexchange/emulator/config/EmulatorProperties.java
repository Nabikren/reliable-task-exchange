package com.reliabletaskexchange.emulator.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Настройки эмулятора ({@code rte.emulator.*}, переменные {@code RTE_EMULATOR_*}). Секретов нет.
 *
 * @param instanceId         идентификатор экземпляра в записях исполнения и lease; пусто — имя хоста + суффикс
 * @param loseResponseHold   сколько удерживать запрос в режиме LOSE_RESPONSE_AFTER_EXECUTION без ответа
 * @param execution          фоновое исполнение принятых операций
 * @param results            отправка результатов (callback C05); выключена по умолчанию
 */
@ConfigurationProperties(prefix = "rte.emulator")
public record EmulatorProperties(
        @DefaultValue("") String instanceId,
        @DefaultValue("20s") Duration loseResponseHold,
        @DefaultValue Execution execution,
        @DefaultValue Results results) {

    public static final String RESULTS_PATH = "/api/external/results";

    public record Execution(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("500ms") Duration pollInterval,
            @DefaultValue("20") int batchSize) {

        public Execution {
            require(pollInterval.toMillis() > 0, "rte.emulator.execution.poll-interval must be positive");
            require(batchSize >= 1 && batchSize <= 1000, "rte.emulator.execution.batch-size must be in 1..1000");
        }
    }

    public record Results(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("http://localhost:8080") URI callbackBaseUrl,
            @DefaultValue("1s") Duration pollInterval,
            @DefaultValue("10") int batchSize,
            @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("5s") Duration requestTimeout,
            @DefaultValue("30s") Duration leaseDuration,
            @DefaultValue("1s") Duration backoffBase,
            @DefaultValue("1m") Duration backoffCap) {

        public Results {
            require(callbackBaseUrl.getScheme() != null
                    && (callbackBaseUrl.getScheme().equals("http") || callbackBaseUrl.getScheme().equals("https"))
                    && callbackBaseUrl.getUserInfo() == null,
                    "rte.emulator.results.callback-base-url must be an http(s) URL without credentials");
            require(pollInterval.toMillis() > 0, "rte.emulator.results.poll-interval must be positive");
            require(batchSize >= 1 && batchSize <= 1000, "rte.emulator.results.batch-size must be in 1..1000");
            require(connectTimeout.toMillis() > 0 && requestTimeout.toMillis() > 0,
                    "rte.emulator.results timeouts must be positive");
            require(leaseDuration.compareTo(connectTimeout.plus(requestTimeout).plusSeconds(2)) > 0,
                    "rte.emulator.results.lease-duration must exceed connect + request timeout + 2s");
            require(backoffBase.toMillis() > 0 && backoffCap.compareTo(backoffBase) >= 0,
                    "rte.emulator.results backoff must satisfy 0 < base <= cap");
        }

        public URI resultsUri() {
            String base = callbackBaseUrl.toString();
            return URI.create((base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + RESULTS_PATH);
        }

        public Duration exchangeDeadline() {
            return connectTimeout.plus(requestTimeout);
        }

        public Results withCallbackBaseUrl(URI url) {
            return new Results(enabled, url, pollInterval, batchSize, connectTimeout, requestTimeout, leaseDuration,
                    backoffBase, backoffCap);
        }
    }

    public EmulatorProperties {
        instanceId = instanceId == null ? "" : instanceId.strip();
        require(instanceId.length() <= 100, "rte.emulator.instance-id must be at most 100 characters");
        require(loseResponseHold.toMillis() > 0, "rte.emulator.lose-response-hold must be positive");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
