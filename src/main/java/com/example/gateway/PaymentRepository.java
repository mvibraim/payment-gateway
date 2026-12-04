package com.example.gateway;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PaymentRepository {

    private final JdbcClient jdbc;

    PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** A payment found by its request key, with the fingerprint of the details it was submitted with. */
    record Keyed(Payment payment, String fingerprint) {}

    /** A pending payment due for an automatic retry, with the card data the retry needs (ADR-0005). */
    record Due(UUID id, String cardNumber, long amount, String currency, int retries) {}

    /**
     * Records a new payment, or does nothing if the merchant already used the request key. The unique constraint on
     * (merchant_id, request_key) decides, so two simultaneous duplicates cannot both insert (ADR-0005). The full card
     * number and CVV are kept until the payment is final (BR-006, BR-013).
     *
     * @return true if this call inserted the payment
     */
    boolean insertIfKeyIsNew(
            Payment payment, String merchantId, String requestKey, String fingerprint, String cardNumber, String cvv) {
        int inserted = jdbc.sql("""
				INSERT INTO payments (id, merchant_id, last4, expiry_month, expiry_year, amount, currency, status,
				                      created_at, request_key, fingerprint, card_number, cvv)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT (merchant_id, request_key) DO NOTHING
				""")
                .params(
                        payment.id().toString(),
                        merchantId,
                        payment.card().last4(),
                        payment.card().expiryMonth(),
                        payment.card().expiryYear(),
                        payment.amount(),
                        payment.currency(),
                        payment.status(),
                        Instant.now().toString(),
                        requestKey,
                        fingerprint,
                        cardNumber,
                        cvv)
                .update();
        return inserted == 1;
    }

    /** Sets a definite answer and discards the full card number and CVV (BR-006, BR-013). */
    void finish(UUID id, String status) {
        jdbc.sql("UPDATE payments SET status = ?, card_number = NULL, cvv = NULL, next_attempt_at = NULL WHERE id = ?")
                .params(status, id.toString())
                .update();
    }

    /** Sets the answer an automatic retry got, counting that retry (FR-010), and discards the card data. */
    void finishAfterRetry(UUID id, String status) {
        jdbc.sql("""
				UPDATE payments SET status = ?, retries = retries + 1, card_number = NULL, cvv = NULL,
				                    next_attempt_at = NULL WHERE id = ?
				""").params(status, id.toString()).update();
    }

    /** Marks the payment pending, to be retried at {@code nextAttempt} (FR-009, FR-010). */
    void markPending(UUID id, Instant nextAttempt) {
        jdbc.sql("UPDATE payments SET status = 'pending', next_attempt_at = ? WHERE id = ?")
                .params(nextAttempt.toString(), id.toString())
                .update();
    }

    /** Counts an automatic retry that got no definite answer and schedules the next (FR-010). */
    void retryFailed(UUID id, Instant nextAttempt) {
        jdbc.sql("UPDATE payments SET retries = retries + 1, next_attempt_at = ? WHERE id = ?")
                .params(nextAttempt.toString(), id.toString())
                .update();
    }

    /**
     * Counts the last automatic retry and gives up: the payment becomes {@code unresolved}, a final status, and its
     * full card number and CVV are discarded (FR-011, BR-006, BR-013).
     */
    void markUnresolved(UUID id) {
        jdbc.sql("""
					UPDATE payments SET status = 'unresolved', retries = retries + 1, card_number = NULL, cvv = NULL,
					                    next_attempt_at = NULL WHERE id = ?
					""").param(id.toString()).update();
    }

    /** Pending payments whose next attempt is due, oldest first. */
    List<Due> findDue(Instant now) {
        return jdbc.sql("""
				SELECT id, card_number, amount, currency, retries FROM payments
				WHERE status = 'pending' AND next_attempt_at <= ? ORDER BY next_attempt_at
				""")
                .param(now.toString())
                .query((rs, n) -> new Due(
                        UUID.fromString(rs.getString("id")),
                        rs.getString("card_number"),
                        rs.getLong("amount"),
                        rs.getString("currency"),
                        rs.getInt("retries")))
                .list();
    }

    /**
     * At startup every payment that isn't final becomes pending and due now: one a stopped process left in progress
     * (FR-012), and one whose next attempt was scheduled for after the restart.
     */
    int resumeAtStartup(Instant now) {
        return jdbc.sql("""
				UPDATE payments SET status = 'pending', next_attempt_at = ?
				WHERE status IN ('in_progress', 'pending')
				""").param(now.toString()).update();
    }

    void delete(UUID id) {
        jdbc.sql("DELETE FROM payments WHERE id = ?").param(id.toString()).update();
    }

    Optional<Keyed> findByKey(String merchantId, String requestKey) {
        return jdbc.sql("""
				SELECT id, status, amount, currency, last4, expiry_month, expiry_year, fingerprint
				FROM payments WHERE merchant_id = ? AND request_key = ?
				""")
                .params(merchantId, requestKey)
                .query((rs, n) -> new Keyed(map(rs), rs.getString("fingerprint")))
                .optional();
    }

    /** Finds a payment only if it belongs to the merchant (BR-004). */
    Optional<Payment> find(String merchantId, UUID id) {
        return jdbc.sql("""
				SELECT id, status, amount, currency, last4, expiry_month, expiry_year
				FROM payments WHERE id = ? AND merchant_id = ?
				""")
                .params(id.toString(), merchantId)
                .query((rs, n) -> map(rs))
                .optional();
    }

    private static Payment map(ResultSet rs) throws SQLException {
        return new Payment(
                UUID.fromString(rs.getString("id")),
                rs.getString("status"),
                rs.getLong("amount"),
                rs.getString("currency"),
                new Payment.Card(rs.getString("last4"), rs.getInt("expiry_month"), rs.getInt("expiry_year")));
    }
}
