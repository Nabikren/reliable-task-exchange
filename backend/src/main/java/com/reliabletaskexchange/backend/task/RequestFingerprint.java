package com.reliabletaskexchange.backend.task;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Версионированный отпечаток нормализованного запроса создания задания.
 *
 * <p>Версия 1: SHA-256 (hex, нижний регистр) от UTF-8 строки
 * {@code "rte.task.create.v1\n" + len(title) + ":" + title + "\n" + len(description) + ":" + description},
 * где {@code len} — число Unicode code points нормализованного поля. Префиксы длины делают канонизацию
 * однозначной и не зависят от порядка свойств JSON. Отпечаток служит только для сравнения повторов и
 * никогда не используется как идентификатор задания.
 */
public final class RequestFingerprint {

    public static final int CURRENT_VERSION = 1;

    private RequestFingerprint() {
    }

    public static String compute(int version, TaskInput input) {
        if (version != 1) {
            throw new IllegalArgumentException("Unsupported fingerprint version: " + version);
        }
        String canonical = "rte.task.create.v1\n"
                + field(input.title()) + "\n"
                + field(input.description());
        return sha256Hex(canonical);
    }

    /**
     * Отпечаток ручного повтора оператора, версия 1: SHA-256 от
     * {@code "rte.operator.retry.v1\n" + taskId + "\n" + len(reason) + ":" + reason}.
     */
    public static String operatorRetry(int version, java.util.UUID taskId, String normalizedReason) {
        if (version != 1) {
            throw new IllegalArgumentException("Unsupported fingerprint version: " + version);
        }
        return sha256Hex("rte.operator.retry.v1\n" + taskId + "\n" + field(normalizedReason));
    }

    /**
     * Отпечаток закрытия инцидента без результата, версия 1: SHA-256 от
     * {@code "rte.operator.resolve-without-result.v1\n" + taskId + "\n" + len(reason) + ":" + reason}.
     */
    public static String operatorResolve(int version, java.util.UUID taskId, String normalizedReason) {
        if (version != 1) {
            throw new IllegalArgumentException("Unsupported fingerprint version: " + version);
        }
        return sha256Hex("rte.operator.resolve-without-result.v1\n" + taskId + "\n" + field(normalizedReason));
    }

    /** Короткая безопасная ссылка на значение для логов и аудита (не раскрывает исходный ключ). */
    public static String reference(String value) {
        return sha256Hex("rte.ref\n" + value).substring(0, 16);
    }

    private static String field(String value) {
        return value.codePointCount(0, value.length()) + ":" + value;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }
}
