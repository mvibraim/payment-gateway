package com.example.gateway;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * In-process simulated bank (ADR-0004). The card number's last digit picks the outcome: 1 is declined, 2 is
 * unavailable the first time the bank sees the card number (kept in memory only) and authorized afterwards, 6 is
 * authorized after the delay {@code bank.slow-delay}, 3 charges but loses its reply the first time, 4 never receives
 * the first attempt (remembered in the database, so it survives a restart), 5 never answers (no charge, no record, every
 * attempt), and anything else is authorized. Requests are recorded by payment ID so a repeat returns the original
 * result without charging again. An unavailable bank and a request it never received record nothing.
 */
@Component
public class SimulatedBank implements Bank {

    private final JdbcClient jdbc;

    private final Duration slowDelay;

    /** Cards ending in 2 that the bank has already turned away once (ADR-0004: in memory, not stored). */
    private final Set<String> turnedAway = ConcurrentHashMap.newKeySet();

    SimulatedBank(JdbcClient jdbc, @Value("${bank.slow-delay:2s}") Duration slowDelay) {
        this.jdbc = jdbc;
        this.slowDelay = slowDelay;
    }

    public static BankResult outcomeFor(String cardNumber) {
        char lastDigit = cardNumber.charAt(cardNumber.length() - 1);
        return lastDigit == '1' ? BankResult.DECLINED : BankResult.AUTHORIZED;
    }

    @Override
    public BankResult charge(UUID paymentId, String cardNumber, long amount, String currency) {
        String id = paymentId.toString();
        String previous = jdbc.sql("SELECT result FROM bank_requests WHERE payment_id = ?")
                .param(id)
                .query(String.class)
                .optional()
                .orElse(null);
        if (previous != null) {
            return BankResult.valueOf(previous.toUpperCase(Locale.ROOT)); // stored lowercase
        }
        if (cardNumber.endsWith("2") && turnedAway.add(cardNumber)) {
            throw new BankUnavailableException();
        }
        if (cardNumber.endsWith("5")) {
            throw new BankNoReplyException(); // never answers, on every attempt: the gateway gives up (ADR-0004)
        }
        if (cardNumber.endsWith("4") && firstAttempt(id)) {
            throw new BankNoReplyException(); // never received: no charge, no record (ADR-0004)
        }
        BankResult result = outcomeFor(cardNumber);
        if (cardNumber.endsWith("6")) {
            pause(); // Holds no connection, so other requests are served meanwhile (ADR-0002).
        }
        jdbc.sql("INSERT INTO bank_requests (payment_id, amount, currency, result, charged) VALUES (?, ?, ?, ?, ?)")
                .params(id, amount, currency, result.name().toLowerCase(), result == BankResult.AUTHORIZED ? 1 : 0)
                .update();
        if (cardNumber.endsWith("3")) {
            // Charged, but the reply is lost. Only the first attempt gets here: a repeat finds the record above.
            throw new BankNoReplyException();
        }
        return result;
    }

    /** True only the first time the bank sees this payment ID; stored, so it survives a restart. */
    private boolean firstAttempt(String paymentId) {
        return jdbc.sql("INSERT OR IGNORE INTO bank_dropped_requests (payment_id) VALUES (?)")
                        .param(paymentId)
                        .update()
                == 1;
    }

    private void pause() {
        try {
            Thread.sleep(slowDelay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
