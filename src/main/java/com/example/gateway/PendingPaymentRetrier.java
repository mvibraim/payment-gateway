package com.example.gateway;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Re-sends pending payments to the bank as the same request, at a fixed interval, until it gives a definite answer
 * (FR-009, FR-010, NFR-003, ADR-0005). The state lives in the database, so retries resume after a restart (FR-012): at
 * startup, the job turns a payment left {@code in_progress} by a stopped process into a pending one. The bank is called
 * with no transaction and no connection held (ADR-0002).
 */
@Component
@EnableScheduling
class PendingPaymentRetrier {

    private static final Logger LOG = LoggerFactory.getLogger(PendingPaymentRetrier.class);

    private final Bank bank;
    private final PaymentRepository payments;
    private final Clock clock;
    private final Duration interval;

    /** Whether payments left over from a previous run were resumed; touched only by the single scheduler thread. */
    private boolean resumed;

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
        if (!resumed) {
            resumeAtStartup();
        }
        for (PaymentRepository.Due due : payments.findDue(Instant.now(clock))) {
            try {
                BankResult result = bank.charge(due.id(), due.cardNumber(), due.amount(), due.currency());
                payments.finishAfterRetry(due.id(), result.name().toLowerCase());
            } catch (BankNoReplyException | BankUnavailableException e) {
                // Still no definite answer: count the retry and try again later (FR-010).
                payments.retryFailed(due.id(), Instant.now(clock).plus(interval));
            }
        }
    }

    /**
     * FR-012: a payment a stopped process left in progress is treated as pending, and pending ones are due now. This
     * runs inside the job, before its first poll, so the database schema exists and no retry goes out before it.
     */
    private void resumeAtStartup() {
        int count = payments.resumeAtStartup(Instant.now(clock));
        resumed = true;
        if (count > 0) {
            LOG.info("Resumed {} payment(s) left over from a previous run", count);
        }
    }
}
