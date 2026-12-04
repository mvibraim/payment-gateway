package com.example.gateway;

/** A repeat arrived while the original request is still being processed (FR-007). */
class PaymentInProgressException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    PaymentInProgressException() {
        super("The original request is still being processed");
    }
}
