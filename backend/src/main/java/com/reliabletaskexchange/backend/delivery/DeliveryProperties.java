package com.reliabletaskexchange.backend.delivery;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Настройки outbox worker ({@code rte.delivery.*}, переменные окружения {@code RTE_DELIVERY_*}).
 * Секретов нет: внешний сервис вызывается без учётных данных пользователей backend.
 *
 * @param enabled          запуск фонового планировщика; по умолчанию выключен до появления эмулятора C04
 * @param externalBaseUrl  базовый URL внешнего сервиса; запрос идёт на {@code /api/external/tasks}
 * @param workerId         идентификатор экземпляра в lease; пусто — имя хоста + случайный суффикс
 * @param pollInterval     пауза между тиками планировщика
 * @param batchSize        максимум записей за один тик (каждая захватывается непосредственно перед отправкой)
 * @param leaseDuration    срок lease; обязан превышать {@link #exchangeDeadline()} + {@link #COMPLETION_ALLOWANCE}
 * @param connectTimeout   таймаут установления соединения
 * @param requestTimeout   таймаут ответа: и заголовков, и полного тела (общий deadline обмена — см. exchangeDeadline)
 */
@ConfigurationProperties(prefix = "rte.delivery")
public record DeliveryProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("http://localhost:8081") URI externalBaseUrl,
        @DefaultValue("") String workerId,
        @DefaultValue("1s") Duration pollInterval,
        @DefaultValue("10") int batchSize,
        @DefaultValue("30s") Duration leaseDuration,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("10s") Duration requestTimeout,
        @DefaultValue Backoff backoff) {

    public static final String EXTERNAL_TASKS_PATH = "/api/external/tasks";

    /**
     * Допуск сверх deadline HTTP-обмена до истечения lease: отмена exchange, планирование потоков и короткая
     * транзакция завершения попытки. Lease обязана покрывать полный worst-case вызов плюс этот допуск.
     */
    public static final Duration COMPLETION_ALLOWANCE = Duration.ofSeconds(2);

    /**
     * Capped exponential backoff: {@code min(cap, base * 2^(n-1))}, затем jitter — равномерное уменьшение
     * задержки не более чем на {@code jitterRatio}. Результат никогда не превышает cap.
     */
    public record Backoff(
            @DefaultValue("1s") Duration base,
            @DefaultValue("5m") Duration cap,
            @DefaultValue("0.5") double jitterRatio) {

        public Backoff {
            require(!base.isNegative() && !base.isZero(), "rte.delivery.backoff.base must be positive");
            require(cap.compareTo(base) >= 0, "rte.delivery.backoff.cap must be >= base");
            require(jitterRatio >= 0.0 && jitterRatio <= 1.0, "rte.delivery.backoff.jitter-ratio must be in [0, 1]");
        }
    }

    public DeliveryProperties {
        require(externalBaseUrl != null && externalBaseUrl.getScheme() != null
                && (externalBaseUrl.getScheme().equals("http") || externalBaseUrl.getScheme().equals("https")),
                "rte.delivery.external-base-url must be an http(s) URL");
        require(externalBaseUrl.getUserInfo() == null, "rte.delivery.external-base-url must not contain credentials");
        require(batchSize >= 1 && batchSize <= 1000, "rte.delivery.batch-size must be in 1..1000");
        require(positive(pollInterval), "rte.delivery.poll-interval must be positive");
        require(positive(connectTimeout), "rte.delivery.connect-timeout must be positive");
        require(positive(requestTimeout), "rte.delivery.request-timeout must be positive");
        require(positive(leaseDuration)
                        && leaseDuration.compareTo(connectTimeout.plus(requestTimeout).plus(COMPLETION_ALLOWANCE)) > 0,
                "rte.delivery.lease-duration must exceed connect-timeout + request-timeout + "
                        + COMPLETION_ALLOWANCE.toSeconds() + "s");
        workerId = workerId == null ? "" : workerId.strip();
        require(workerId.length() <= 100, "rte.delivery.worker-id must be at most 100 characters");
    }

    /**
     * Верхняя граница одного HTTP-обмена в {@link ExternalTaskClient}: соединение, отправка, заголовки и полное
     * тело ответа. По её истечении обмен отменяется.
     */
    public Duration exchangeDeadline() {
        return connectTimeout.plus(requestTimeout);
    }

    public URI externalTasksUri() {
        String base = externalBaseUrl.toString();
        return URI.create((base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + EXTERNAL_TASKS_PATH);
    }

    public DeliveryProperties withExternalBaseUrl(URI url) {
        return new DeliveryProperties(enabled, url, workerId, pollInterval, batchSize, leaseDuration, connectTimeout,
                requestTimeout, backoff);
    }

    private static boolean positive(Duration d) {
        return d != null && !d.isNegative() && !d.isZero();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
