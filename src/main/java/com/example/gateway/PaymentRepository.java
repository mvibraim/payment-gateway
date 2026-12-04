package com.example.gateway;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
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

    /**
     * Records a new payment, or does nothing if the merchant already used the request key. The unique constraint on
     * (merchant_id, request_key) decides, so two simultaneous duplicates cannot both insert (ADR-0005).
     *
     * @return true if this call inserted the payment
     */
    boolean insertIfKeyIsNew(Payment payment, String merchantId, String requestKey, String fingerprint) {
        int inserted = jdbc.sql("""
				INSERT INTO payments (id, merchant_id, last4, expiry_month, expiry_year, amount, currency, status,
				                      created_at, request_key, fingerprint)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
                        fingerprint)
                .update();
        return inserted == 1;
    }

    void updateStatus(UUID id, String status) {
        jdbc.sql("UPDATE payments SET status = ? WHERE id = ?")
                .params(status, id.toString())
                .update();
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
