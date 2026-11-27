package com.reliabletaskexchange.backend.delivery;

/** Источник jitter для backoff; в тестах подменяется детерминированной реализацией. */
@FunctionalInterface
public interface DeliveryRandom {

    /** Значение из [0, 1). */
    double nextUnit();
}
