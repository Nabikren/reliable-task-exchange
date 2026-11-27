package com.reliabletaskexchange.backend.web;

import java.util.List;
import org.springframework.http.HttpStatus;

/** Ожидаемая бизнес-ошибка API со стабильным машинным кодом. Отображается в application/problem+json. */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final ErrorCode code;
    private final List<FieldViolation> violations;

    public ApiException(HttpStatus status, ErrorCode code, String detail, List<FieldViolation> violations) {
        super(detail);
        this.status = status;
        this.code = code;
        this.violations = List.copyOf(violations);
    }

    public ApiException(HttpStatus status, ErrorCode code, String detail) {
        this(status, code, detail, List.of());
    }

    public static ApiException validation(List<FieldViolation> violations) {
        return new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_FAILED, "Request validation failed",
                violations);
    }

    public HttpStatus status() {
        return status;
    }

    public ErrorCode code() {
        return code;
    }

    public List<FieldViolation> violations() {
        return violations;
    }
}
