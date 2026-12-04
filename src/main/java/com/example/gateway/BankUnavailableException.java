package com.example.gateway;

/** The bank could not be reached, so the request never arrived and nothing was charged (FR-008, ADR-0004). */
public class BankUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BankUnavailableException() {
        super("The bank is unavailable");
    }
}
