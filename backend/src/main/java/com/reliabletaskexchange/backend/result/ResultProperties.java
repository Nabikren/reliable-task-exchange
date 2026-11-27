package com.reliabletaskexchange.backend.result;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Настройки inbox результатов ({@code rte.results.*}).
 *
 * @param maxBodyBytes      предел тела callback; читается не более {@code maxBodyBytes + 1} байт
 * @param storedPrefixBytes сколько первых байтов oversized-тела сохраняется в receipt
 */
@ConfigurationProperties(prefix = "rte.results")
public record ResultProperties(
        @DefaultValue("16384") int maxBodyBytes,
        @DefaultValue("1024") int storedPrefixBytes) {

    /** Совпадает с ограничением {@code octet_length(raw_payload) <= 16384} в БД. */
    public static final int HARD_LIMIT = 16384;

    public ResultProperties {
        if (maxBodyBytes < 256 || maxBodyBytes > HARD_LIMIT) {
            throw new IllegalArgumentException("rte.results.max-body-bytes must be in 256.." + HARD_LIMIT);
        }
        if (storedPrefixBytes < 0 || storedPrefixBytes > maxBodyBytes) {
            throw new IllegalArgumentException("rte.results.stored-prefix-bytes must be in 0..max-body-bytes");
        }
    }
}
