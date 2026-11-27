package com.reliabletaskexchange.backend.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RetryBackoffTest {

    private final RetryBackoff backoff = new RetryBackoff(
            new DeliveryProperties.Backoff(Duration.ofSeconds(1), Duration.ofMinutes(5), 0.5));

    @Test
    void growsExponentiallyUntilCap() {
        assertThat(backoff.delay(1, 0.0)).isEqualTo(Duration.ofSeconds(1));
        assertThat(backoff.delay(2, 0.0)).isEqualTo(Duration.ofSeconds(2));
        assertThat(backoff.delay(3, 0.0)).isEqualTo(Duration.ofSeconds(4));
        assertThat(backoff.delay(9, 0.0)).isEqualTo(Duration.ofSeconds(256));
        assertThat(backoff.delay(10, 0.0)).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void veryLargeAttemptNumbersNeverOverflowOrExceedCap() {
        for (long n : new long[] {30, 62, 63, 64, 1_000, Integer.MAX_VALUE, Long.MAX_VALUE}) {
            assertThat(backoff.delay(n, 0.0)).as("attempt %d", n).isEqualTo(Duration.ofMinutes(5));
            assertThat(backoff.delay(n, 0.999)).as("attempt %d jittered", n)
                    .isBetween(Duration.ofSeconds(150), Duration.ofMinutes(5));
        }
        assertThat(backoff.delay(0, 0.0)).isEqualTo(Duration.ofSeconds(1));
        assertThat(backoff.delay(-5, 0.0)).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void jitterIsDeterministicAndBounded() {
        assertThat(backoff.delay(4, 0.0)).isEqualTo(Duration.ofSeconds(8));
        assertThat(backoff.delay(4, 0.5)).isEqualTo(Duration.ofSeconds(6));
        assertThat(backoff.delay(4, 1.0)).isEqualTo(Duration.ofSeconds(4));
        assertThat(backoff.delay(4, 7.0)).isEqualTo(Duration.ofSeconds(4)); // вне [0,1] — ограничивается
        assertThat(backoff.delay(4, Double.NaN)).isEqualTo(Duration.ofSeconds(8));
        RetryBackoff noJitter = new RetryBackoff(new DeliveryProperties.Backoff(Duration.ofMillis(250),
                Duration.ofSeconds(1), 0.0));
        assertThat(noJitter.delay(1, 0.9)).isEqualTo(Duration.ofMillis(250));
        assertThat(noJitter.delay(5, 0.9)).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void configurationIsValidated() {
        assertThatThrownBy(() -> new DeliveryProperties.Backoff(Duration.ZERO, Duration.ofSeconds(1), 0.5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryProperties.Backoff(Duration.ofSeconds(2), Duration.ofSeconds(1), 0.5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryProperties.Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 1.5))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
