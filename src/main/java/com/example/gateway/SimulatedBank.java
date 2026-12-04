package com.example.gateway;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * In-process simulated bank (ADR-0004). The card number's last digit picks the outcome: 1 is declined, 2 is
 * unavailable the first time the bank sees the card number (kept in memory only) and authorized afterwards, 6 is
 * authorized after the delay {@code bank.slow-delay}, and anything else is authorized. Requests are recorded by
 * payment ID so a repeat returns the original result without charging again. An unavailable bank records nothing.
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
            return BankResult.valueOf(previous);
        }
        if (cardNumber.endsWith("2") && turnedAway.add(cardNumber)) {
            throw new BankUnavailableException();
        }
        BankResult result = outcomeFor(cardNumber);
        if (cardNumber.endsWith("6")) {
            pause(); // Holds no connection, so other requests are served meanwhile (ADR-0002).
        }
        jdbc.sql("INSERT INTO bank_requests (payment_id, amount, currency, result, charged) VALUES (?, ?, ?, ?, ?)")
                .params(id, amount, currency, result.name().toLowerCase(), result == BankResult.AUTHORIZED ? 1 : 0)
                .update();
        return result;
    }

    private void pause() {
        try {
            Thread.sleep(slowDelay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
