package com.reliabletaskexchange.backend.task.api;

import com.reliabletaskexchange.backend.web.ApiException;
import com.reliabletaskexchange.backend.web.FieldViolation;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Проверка параметров постраничного чтения: page ≥ 0, 1 ≤ size ≤ {@value #MAX_SIZE}. */
final class PageParams {

    static final int DEFAULT_SIZE = 20;
    static final int MAX_SIZE = 100;
    static final int MAX_PAGE = 1_000_000;

    private PageParams() {
    }

    record Validated(int page, int size) {
    }

    static Validated validate(String rawPage, String rawSize) {
        List<FieldViolation> violations = new ArrayList<>();
        int page = parse("page", rawPage, 0, 0, MAX_PAGE, violations);
        int size = parse("size", rawSize, DEFAULT_SIZE, 1, MAX_SIZE, violations);
        if (!violations.isEmpty()) {
            throw ApiException.validation(violations);
        }
        return new Validated(page, size);
    }

    static UUID taskId(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            throw ApiException.validation(List.of(new FieldViolation("taskId", "INVALID_FORMAT", "Must be a UUID")));
        }
    }

    private static int parse(String field, String raw, int defaultValue, int min, int max,
            List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int value = Integer.parseInt(raw.strip());
            if (value < min || value > max) {
                violations.add(new FieldViolation(field, "OUT_OF_RANGE", "Allowed range " + min + ".." + max));
            }
            return value;
        } catch (NumberFormatException ex) {
            violations.add(new FieldViolation(field, "INVALID_FORMAT", "Must be an integer"));
            return defaultValue;
        }
    }
}
