package com.example.gateway;

import java.util.UUID;

/** The gateway's view of the bank (ADR-0004). A repeated request with the same payment ID never charges twice. */
public interface Bank {

    /**
     * @throws BankUnavailableException if the request never reached the bank, so nothing was charged (FR-008)
     * @throws BankNoReplyException if no answer came back, so the outcome is unknown (FR-009)
     */
    BankResult charge(UUID paymentId, String cardNumber, long amount, String currency);
}
