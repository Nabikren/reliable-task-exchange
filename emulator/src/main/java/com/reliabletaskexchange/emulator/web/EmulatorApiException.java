package com.reliabletaskexchange.emulator.web;

import org.springframework.http.HttpStatus;

/** Ожидаемая ошибка API эмулятора со стабильным машинным кодом (поле {@code code} в problem+json). */
public class EmulatorApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public EmulatorApiException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }
}
