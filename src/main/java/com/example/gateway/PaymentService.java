package com.example.gateway;

import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
class PaymentService {

    /** The payment to return and whether this request created it (201) or repeated a known key (200). */
    record Outcome(Payment payment, boolean created) {}

    private final Bank bank;
    private final PaymentRepository payments;
    private final RequestFingerprint fingerprints;

    PaymentService(Bank bank, PaymentRepository payments, RequestFingerprint fingerprints) {
        this.bank = bank;
        this.payments = payments;
        this.fingerprints = fingerprints;
    }

    /**
     * Records the payment as {@code in_progress}, calls the bank, then sets its result (ADR-0005). If the bank is
     * unavailable the record is deleted and the exception propagates (FR-008, BR-011). The insert is the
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
        if (!payments.insertIfKeyIsNew(recorded, merchantId, requestKey, fingerprint)) {
            return new Outcome(existing(merchantId, requestKey, fingerprint), false);
        }
        BankResult result;
        try {
            result = bank.charge(id, number, request.amount(), request.currency());
        } catch (BankUnavailableException e) {
            payments.delete(id); // BR-011: no record, so the key stays free for a retry (FR-008)
            throw e;
        }
        String status = result.name().toLowerCase();
        payments.updateStatus(id, status);
        return new Outcome(new Payment(id, status, recorded.amount(), recorded.currency(), recorded.card()), true);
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
