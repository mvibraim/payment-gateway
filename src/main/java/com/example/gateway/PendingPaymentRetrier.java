package com.example.gateway;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Re-sends pending payments to the bank as the same request, at a fixed interval, until it gives a definite answer
 * or the 10th retry fails and the payment becomes unresolved (FR-009 to FR-011, NFR-003, ADR-0005). The state lives in
 * the database, so retries resume after a restart (FR-012): once all beans exist, which is after the schema is
 * applied and before the web server and the scheduler start, a payment left {@code in_progress} by a stopped process
 * becomes pending. The job itself polls only {@code pending} rows, so it never sends a live {@code in_progress}
 * payment to the bank a second time (BR-001). The bank is called with no transaction and no connection held
 * (ADR-0002). Only an error from the bank call counts as a failed retry (BR-015); if storing the bank's definite
 * answer fails, the payment stays pending and is sent again at the next poll without counting (BR-016, ADR-0004).
 */
@Component
@EnableScheduling
class PendingPaymentRetrier implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(PendingPaymentRetrier.class);

    /** Automatic retries after the original attempt, so 11 bank requests in all (FR-010, FR-011, A-016). */
    static final int MAX_RETRIES = 10;

    private final Bank bank;
    private final PaymentRepository payments;
    private final Clock clock;
    private final Duration interval;

    PendingPaymentRetrier(
            Bank bank,
            PaymentRepository payments,
            Clock clock,
            @Value("${gateway.retry.interval:5s}") Duration interval) {
        this.bank = bank;
        this.payments = payments;
        this.clock = clock;
        this.interval = interval;
    }

    @Scheduled(fixedDelayString = "${gateway.retry.interval:5s}")
    void retryDuePayments() {
        for (PaymentRepository.Due due : payments.findDue(Instant.now(clock))) {
            BankResult result;
            try {
                result = bank.charge(due.id(), due.cardNumber(), due.amount(), due.currency());
            } catch (RuntimeException e) {
                // No definite answer (BR-002: never a decline): no reply, unavailable, or an unexpected error (BR-015),
                // which counts against this payment only. After the 10th retry, give up (FR-011).
                if (!(e instanceof BankNoReplyException || e instanceof BankUnavailableException)) {
                    LOG.error("Unexpected bank error retrying payment {}", due.id(), e);
                }
                if (due.retries() + 1 >= MAX_RETRIES) {
                    payments.markUnresolved(due.id());
                } else {
                    payments.retryFailed(due.id(), Instant.now(clock).plus(interval));
                }
                continue;
            }
            try {
                payments.finishAfterRetry(due.id(), result.name().toLowerCase());
            } catch (RuntimeException e) {
                // BR-016: the bank answered, so this isn't a failed retry. The payment stays pending and due, and the
                // next poll sends the same request again; the bank's repeat recognition charges it at most once.
                LOG.error(
                        "Could not store the bank's answer for payment {}: {}",
                        due.id(),
                        e.getClass().getName());
            }
        }
    }

    /**
     * FR-012: a payment a stopped process left in progress is treated as pending, and pending ones are due now. Runs
     * before the web server accepts requests and before the first poll, so no live payment is mistaken for a
     * left-over one and no retry goes out before it.
     */
    @Override
    public void afterSingletonsInstantiated() {
        int count = payments.resumeAtStartup(Instant.now(clock));
        if (count > 0) {
            LOG.info("Resumed {} payment(s) left over from a previous run", count);
        }
    }
}
