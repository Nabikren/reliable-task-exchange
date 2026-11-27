package com.reliabletaskexchange.backend.delivery;

/**
 * Классифицированный исход HTTP-отправки. {@code errorDetail} формируется backend, а не копируется из ответа
 * внешнего сервиса, поэтому не содержит payload, секретов или неограниченного текста.
 */
public record DeliveryResult(AttemptOutcome outcome, Integer httpStatus, String errorCode, String errorDetail) {

    public static DeliveryResult of(AttemptOutcome outcome, Integer httpStatus, String errorCode, String errorDetail) {
        return new DeliveryResult(outcome, httpStatus, errorCode, errorDetail);
    }
}
