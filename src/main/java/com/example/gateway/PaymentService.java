package com.example.gateway;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
class PaymentService {

    private static final Logger LOG = LoggerFactory.getLogger(PaymentService.class);

    /** The payment to return and whether this request created it (201) or repeated a known key (200). */
    record Outcome(Payment payment, boolean created) {}

    private final Bank bank;
    private final PaymentRepository payments;
    private final RequestFingerprint fingerprints;
    private final Clock clock;
    private final Duration retryInterval;

    PaymentService(
            Bank bank,
            PaymentRepository payments,
            RequestFingerprint fingerprints,
            Clock clock,
            @Value("${gateway.retry.interval:5s}") Duration retryInterval) {
        this.bank = bank;
        this.payments = payments;
        this.fingerprints = fingerprints;
        this.clock = clock;
        this.retryInterval = retryInterval;
    }

    /**
     * Records the payment as {@code in_progress} with its full card number and CVV, calls the bank, then sets its
     * result and discards the card data (ADR-0005, BR-006, BR-013). If the bank is unavailable the record is deleted
     * and the exception propagates (FR-008, BR-011). If no reply comes back the payment becomes {@code pending} and
     * the retry job takes over (FR-009); so does any other bank exception (BR-015). The insert is the
     * only step that decides who owns the request key, so a duplicate never reaches the bank (BR-001, FR-007). The
     * bank call is outside any transaction (ADR-0002).
     */
    Outcome submit(String merchantId, String requestKey, PaymentRequest request) {
        UUID id = UUID.randomUUID();
        String number = request.cardNumber();
        String fingerprint = fingerprints.of(request);
        Payment recorded = new Payment(
                id,
                "in_progress",
                request.amount(),
                request.currency(),
                new Payment.Card(number.substring(number.length() - 4), request.expiryMonth(), request.expiryYear()));
        if (!payments.insertIfKeyIsNew(recorded, merchantId, requestKey, fingerprint, number, request.cvv())) {
            return new Outcome(existing(merchantId, requestKey, fingerprint), false);
        }
        BankResult result;
        try {
            result = bank.charge(id, number, request.amount(), request.currency());
        } catch (BankUnavailableException e) {
            payments.delete(id); // BR-011: no record, so the key stays free for a retry (FR-008)
            throw e;
        } catch (BankNoReplyException e) {
            // FR-009: the bank may have charged, so this is never a decline (BR-002). Keep the card data for the retry.
            payments.markPending(id, Instant.now(clock).plus(retryInterval));
            return new Outcome(withStatus(recorded, "pending"), true);
        } catch (RuntimeException e) {
            // BR-015: any other failure is an unknown outcome too, never a decline (BR-002). Log the ID only (BR-005).
            LOG.error("Unexpected bank error for payment {}; treating it as pending", id, e);
            payments.markPending(id, Instant.now(clock).plus(retryInterval));
            return new Outcome(withStatus(recorded, "pending"), true);
        }
        String status = result.name().toLowerCase();
        payments.finish(id, status);
        return new Outcome(withStatus(recorded, status), true);
    }

    private static Payment withStatus(Payment payment, String status) {
        return new Payment(payment.id(), status, payment.amount(), payment.currency(), payment.card());
    }

    /** A known key: reject different details (FR-006) or an unfinished original (FR-007), else return it (FR-005). */
    private Payment existing(String merchantId, String requestKey, String fingerprint) {
        PaymentRepository.Keyed keyed = payments.findByKey(merchantId, requestKey)
                .orElseThrow(() -> new IllegalStateException("Request key conflict without a stored payment"));
        if (!keyed.fingerprint().equals(fingerprint)) {
            throw new KeyReusedException();
        }
        if ("in_progress".equals(keyed.payment().status())) {
            throw new PaymentInProgressException();
        }
        return keyed.payment();
    }

    Optional<Payment> find(String merchantId, UUID id) {
        return payments.find(merchantId, id);
    }
}
