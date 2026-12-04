package com.example.gateway;

/** A request key was reused with different payment details (FR-006). */
class KeyReusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    KeyReusedException() {
        super("Request key was already used with different payment details");
    }
}
