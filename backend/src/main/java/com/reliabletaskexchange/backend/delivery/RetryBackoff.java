package com.reliabletaskexchange.backend.delivery;

import java.time.Duration;

/**
 * Чистый расчёт задержки перед следующей попыткой. Общего лимита попыток нет: номер попытки влияет только
 * на задержку, которая растёт экспоненциально до cap и не переполняется при любых номерах.
 */
public final class RetryBackoff {

    private final long baseMillis;
    private final long capMillis;
    private final double jitterRatio;

    public RetryBackoff(DeliveryProperties.Backoff config) {
        this.baseMillis = Math.max(1, config.base().toMillis());
        this.capMillis = Math.max(baseMillis, config.cap().toMillis());
        this.jitterRatio = config.jitterRatio();
    }

    /** Задержка без jitter для завершённой попытки с номером {@code attemptNumber} (с 1). */
    public long exponentialMillis(long attemptNumber) {
        long exponent = Math.max(0, attemptNumber - 1);
        if (exponent >= 62 || baseMillis > (capMillis >> exponent)) {
            return capMillis;
        }
        return Math.min(capMillis, baseMillis << exponent);
    }

    /**
     * @param attemptNumber номер только что завершившейся попытки (с 1)
     * @param unitRandom    значение из [0, 1); 0 — без уменьшения, близко к 1 — уменьшение на jitterRatio
     */
    public Duration delay(long attemptNumber, double unitRandom) {
        double r = Double.isNaN(unitRandom) ? 0.0 : Math.min(Math.max(unitRandom, 0.0), 1.0);
        long exponential = exponentialMillis(attemptNumber);
        long reduced = Math.round(exponential * (1.0 - jitterRatio * r));
        return Duration.ofMillis(Math.max(1, Math.min(capMillis, reduced)));
    }
}
