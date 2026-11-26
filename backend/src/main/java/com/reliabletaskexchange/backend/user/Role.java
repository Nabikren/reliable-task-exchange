package com.reliabletaskexchange.backend.user;

/** Внутренние коды ролей. Русские подписи живут только во frontend. */
public enum Role {
    INITIATOR,
    OPERATOR;

    public String authority() {
        return "ROLE_" + name();
    }
}
