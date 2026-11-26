package com.reliabletaskexchange.emulator.health;

import java.time.Instant;

/** Публичный ответ health-проверки. Значения полей — стабильные машинные коды, не тексты UI. */
public record HealthResponse(String service, ComponentStatus status, ComponentStatus database, Instant checkedAt) {
}
