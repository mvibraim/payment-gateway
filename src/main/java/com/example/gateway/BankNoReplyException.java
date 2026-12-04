package com.example.gateway;

/** No answer came back, so the bank may or may not have processed the request: the outcome is unknown (FR-009). */
public class BankNoReplyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BankNoReplyException() {
        super("The bank did not reply");
    }
}
