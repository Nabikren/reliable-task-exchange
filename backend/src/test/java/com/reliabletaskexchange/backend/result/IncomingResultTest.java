package com.reliabletaskexchange.backend.result;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Строгая валидация v1 и канонический отпечаток сообщения результата. */
class IncomingResultTest {

    private static final String M = "11111111-2222-3333-4444-555555555555";
    private static final String B = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

    private static IncomingResult.Parsed parse(String json) {
        return IncomingResult.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String valid(String override) {
        String base = "{\"schemaVersion\":1,\"messageId\":\"" + M + "\",\"businessKey\":\"" + B
                + "\",\"resultStatus\":\"COMPLETED\",\"externalCreatedAt\":\"2033-01-01T10:00:00Z\",\"details\":\"Готово\"";
        return base + override + "}";
    }

    @Test
    void canonicalFingerprintIgnoresFormattingFieldOrderOffsetAndDetailsPadding() {
        IncomingResult.Parsed a = parse(valid(""));
        IncomingResult.Parsed b = parse("{ \"details\": \"  Готово\\t\", \"externalCreatedAt\": \"2033-01-01T13:00:00.000+03:00\","
                + " \"resultStatus\": \"COMPLETED\", \"businessKey\": \"" + B.toUpperCase() + "\", \"messageId\": \"" + M
                + "\", \"schemaVersion\": 1 }");
        assertThat(a.valid()).isNotNull();
        assertThat(b.valid()).isNotNull();
        assertThat(b.valid().fingerprint()).isEqualTo(a.valid().fingerprint());
        assertThat(b.valid().details()).isEqualTo("Готово");

        IncomingResult.Parsed other = parse(valid("").replace("Готово", "Иначе"));
        assertThat(other.valid().fingerprint()).isNotEqualTo(a.valid().fingerprint());
        IncomingResult.Parsed otherStatus = parse(valid("").replace("COMPLETED", "STARTED"));
        assertThat(otherStatus.valid().fingerprint()).isNotEqualTo(a.valid().fingerprint());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "''|MALFORMED_JSON|",
            "[1,2]|MALFORMED_JSON|",
            "{\"schemaVersion\":1|MALFORMED_JSON|",
            "{\"schemaVersion\":1,\"schemaVersion\":1}|MALFORMED_JSON|",
            "{}{}|MALFORMED_JSON|",
            "{\"schemaVersion\":\"1\"}|INVALID_FIELD|schemaVersion",
            "{\"schemaVersion\":2}|SCHEMA_VERSION_UNSUPPORTED|schemaVersion",
            "{\"schemaVersion\":1,\"messageId\":\"1-1-1-1-1\"}|INVALID_FIELD|messageId",
            "{\"schemaVersion\":1,\"extra\":true}|INVALID_FIELD|extra"})
    void structuralErrorsArePermanentRejections(String json, String outcome, String field) {
        IncomingResult.Parsed parsed = parse(json);
        assertThat(parsed.valid()).isNull();
        assertThat(parsed.rejection().name()).isEqualTo(outcome);
        assertThat(parsed.field()).isEqualTo(field);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"resultStatus\":\"COMPLETED\"|\"resultStatus\":\"DONE\"|resultStatus",
            "\"resultStatus\":\"COMPLETED\"|\"resultStatus\":null|resultStatus",
            "2033-01-01T10:00:00Z|2033-01-01 10:00:00|externalCreatedAt",
            "2033-01-01T10:00:00Z|2033-01-01T10:00:00|externalCreatedAt",
            "2033-01-01T10:00:00Z|2033-02-30T10:00:00Z|externalCreatedAt",
            "\"details\":\"Готово\"|\"details\":\"   \"|details",
            "\"details\":\"Готово\"|\"details\":7|details"})
    void invalidFieldsAreReportedByName(String from, String to, String field) {
        IncomingResult.Parsed parsed = parse(valid("").replace(from, to));
        assertThat(parsed.valid()).isNull();
        assertThat(parsed.rejection()).isEqualTo(ResultOutcome.INVALID_FIELD);
        assertThat(parsed.field()).isEqualTo(field);
    }

    @Test
    void detailsLimitIs300CodePointsAfterTrim() {
        assertThat(parse(valid("").replace("Готово", "я".repeat(300))).valid()).isNotNull();
        assertThat(parse(valid("").replace("Готово", "я".repeat(301))).rejection()).isEqualTo(ResultOutcome.INVALID_FIELD);
        assertThat(parse(valid("").replace("Готово", " " + "я".repeat(300) + " ")).valid()).isNotNull();
    }

    @Test
    void outcomesMapToPermanentOrSuccessStatuses() {
        for (ResultOutcome outcome : ResultOutcome.values()) {
            assertThat(outcome.httpStatus()).isLessThan(500);
            assertThat(outcome.success()).isEqualTo(outcome == ResultOutcome.ACCEPTED || outcome == ResultOutcome.DUPLICATE);
        }
    }
}
