package com.reliabletaskexchange.backend.result;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Строгий разбор и валидация сообщения результата v1 ({@code docs/result-api.md}) из сырых байтов.
 *
 * <p>Канонический отпечаток версии 1 — SHA-256 от UTF-8 строки
 * {@code "rte.result.v1\n" + messageId + "\n" + businessKey + "\n" + resultStatus + "\n" + externalCreatedAt
 * + "\n" + len(details) + ":" + details}, где UUID — в нижнем регистре, время — {@link Instant#toString()} в UTC,
 * {@code details} — после trim, {@code len} — число code points. Пробелы JSON, порядок полей и запись смещения
 * времени ({@code +03:00} или {@code Z}) на отпечаток не влияют.
 */
public final class IncomingResult {

    public static final int SUPPORTED_SCHEMA_VERSION = 1;
    public static final int DETAILS_MAX_LENGTH = 300;

    private static final Set<String> FIELDS = Set.of("schemaVersion", "messageId", "businessKey", "resultStatus",
            "externalCreatedAt", "details");
    private static final Pattern UUID_PATTERN =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /** Валидированное сообщение. */
    public record Valid(int schemaVersion, UUID messageId, UUID businessKey, String resultStatus,
            Instant externalCreatedAt, String details, String fingerprint) {
    }

    /** Результат разбора: либо {@code valid}, либо постоянный отказ с кодом и (если известно) полем. */
    public record Parsed(Valid valid, ResultOutcome rejection, String field) {

        static Parsed ok(Valid valid) {
            return new Parsed(valid, null, null);
        }

        static Parsed reject(ResultOutcome outcome, String field) {
            return new Parsed(null, outcome, field);
        }
    }

    private IncomingResult() {
    }

    public static Parsed parse(byte[] body) {
        if (body.length == 0) {
            return Parsed.reject(ResultOutcome.MALFORMED_JSON, null);
        }
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JacksonException ex) {
            return Parsed.reject(ResultOutcome.MALFORMED_JSON, null);
        }
        if (root == null || !root.isObject()) {
            return Parsed.reject(ResultOutcome.MALFORMED_JSON, null);
        }
        for (String name : root.propertyNames()) {
            if (!FIELDS.contains(name)) {
                return Parsed.reject(ResultOutcome.INVALID_FIELD, truncate(name));
            }
        }

        JsonNode version = root.get("schemaVersion");
        if (version == null || !version.isIntegralNumber() || !version.canConvertToInt()) {
            return Parsed.reject(ResultOutcome.INVALID_FIELD, "schemaVersion");
        }
        if (version.intValue() != SUPPORTED_SCHEMA_VERSION) {
            return Parsed.reject(ResultOutcome.SCHEMA_VERSION_UNSUPPORTED, "schemaVersion");
        }
        UUID messageId = uuid(root.get("messageId"));
        if (messageId == null) {
            return Parsed.reject(ResultOutcome.INVALID_FIELD, "messageId");
        }
        UUID businessKey = uuid(root.get("businessKey"));
        if (businessKey == null) {
            return Parsed.reject(ResultOutcome.INVALID_FIELD, "businessKey");
        }
        JsonNode status = root.get("resultStatus");
        if (status == null || !status.isString()
                || !("STARTED".equals(status.stringValue()) || "COMPLETED".equals(status.stringValue()))) {
            return Parsed.reject(ResultOutcome.INVALID_FIELD, "resultStatus");
        }
        Instant createdAt = instant(root.get("externalCreatedAt"));
        if (createdAt == null) {
            return Parsed.reject(ResultOutcome.INVALID_FIELD, "externalCreatedAt");
        }
        JsonNode detailsNode = root.get("details");
        if (detailsNode == null || !detailsNode.isString()) {
            return Parsed.reject(ResultOutcome.INVALID_FIELD, "details");
        }
        String details = detailsNode.stringValue().strip();
        int length = details.codePointCount(0, details.length());
        if (details.isEmpty() || length > DETAILS_MAX_LENGTH || details.chars().anyMatch(c -> c == 0)) {
            return Parsed.reject(ResultOutcome.INVALID_FIELD, "details");
        }
        String resultStatus = status.stringValue();
        return Parsed.ok(new Valid(SUPPORTED_SCHEMA_VERSION, messageId, businessKey, resultStatus, createdAt, details,
                fingerprint(messageId, businessKey, resultStatus, createdAt, details)));
    }

    public static String fingerprint(UUID messageId, UUID businessKey, String resultStatus, Instant createdAt,
            String details) {
        String canonical = "rte.result.v1\n" + messageId + "\n" + businessKey + "\n" + resultStatus + "\n"
                + createdAt + "\n" + details.codePointCount(0, details.length()) + ":" + details;
        return sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private static UUID uuid(JsonNode node) {
        if (node == null || !node.isString() || !UUID_PATTERN.matcher(node.stringValue()).matches()) {
            return null;
        }
        return UUID.fromString(node.stringValue());
    }

    /** RFC 3339: дата, время и обязательное смещение ({@code Z} или {@code ±hh:mm}). */
    private static Instant instant(JsonNode node) {
        if (node == null || !node.isString()) {
            return null;
        }
        String value = node.stringValue();
        if (value.length() > 64 || !value.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?(Z|[+-]\\d{2}:\\d{2})$")) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static String truncate(String name) {
        return name.length() <= 64 ? name : name.substring(0, 64);
    }
}
