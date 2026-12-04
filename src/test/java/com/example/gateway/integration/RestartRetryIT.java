package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.gateway.Bank;
import com.example.gateway.BankNoReplyException;
import com.example.gateway.PaymentGatewayApplication;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Retries continue after a restart: FR-012, AC-015 (ADR-0005). The test starts the gateway once to create the schema,
 * stops it, writes a pending and an in-progress payment into the database file, then starts the gateway on that file.
 */
class RestartRetryIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    /** Replaces the bank with one that never answers and counts its calls, so the test can count attempts. */
    @Configuration
    static class NeverAnswersBank {
        static final AtomicInteger CALLS = new AtomicInteger();

        @Bean
        @Primary
        Bank neverAnswers() {
            return (UUID paymentId, String cardNumber, long amount, String currency) -> {
                CALLS.incrementAndGet();
                throw new BankNoReplyException();
            };
        }
    }

    @TempDir
    Path tempDir;

    private ConfigurableApplicationContext start(String dbFile) {
        return SpringApplication.run(
                PaymentGatewayApplication.class,
                "--spring.main.web-application-type=none",
                "--gateway.db.path=" + tempDir.resolve(dbFile),
                "--gateway.retry.interval=100ms");
    }

    private static void insertPayment(
            JdbcClient jdbc, UUID id, String status, String card, String cvv, Instant nextAttempt) {
        jdbc.sql("""
				INSERT INTO payments (id, merchant_id, last4, expiry_month, expiry_year, amount, currency, status,
				                      created_at, request_key, fingerprint, card_number, cvv, retries, next_attempt_at)
				VALUES (?, 'm-1', ?, 12, 2030, 5000, 'USD', ?, ?, ?, 'f', ?, ?, 0, ?)
				""")
                .params(
                        id.toString(),
                        card.substring(card.length() - 4),
                        status,
                        Instant.now().toString(),
                        UUID.randomUUID().toString(),
                        card,
                        cvv,
                        nextAttempt == null ? null : nextAttempt.toString())
                .update();
    }

    private static void bankCharged(JdbcClient jdbc, UUID id) {
        jdbc.sql("INSERT INTO bank_requests (payment_id, amount, currency, result, charged) "
                        + "VALUES (?, 5000, 'USD', 'authorized', 1)")
                .param(id.toString())
                .update();
    }

    private static String statusOf(JdbcClient jdbc, UUID id) {
        return jdbc.sql("SELECT status FROM payments WHERE id = ?")
                .param(id.toString())
                .query(String.class)
                .single();
    }

    @Test
    void pendingAndInProgressPaymentsAreRetriedAfterARestartAndChargedOnce() { // AC-015
        UUID pending = UUID.randomUUID(); // never received by the bank
        UUID interrupted = UUID.randomUUID(); // the process stopped mid-call after the bank charged
        UUID interruptedUnseen = UUID.randomUUID(); // the process stopped mid-call before the bank saw it

        // A first run with a long interval only creates the schema; this stands in for the crashed gateway.
        try (ConfigurableApplicationContext seed = SpringApplication.run(
                PaymentGatewayApplication.class,
                "--spring.main.web-application-type=none",
                "--gateway.db.path=" + tempDir.resolve("restart.db"),
                "--gateway.retry.interval=1h")) {
            JdbcClient jdbc = seed.getBean(JdbcClient.class);
            // Scheduled for after the restart: the restart itself must make it due.
            insertPayment(
                    jdbc,
                    pending,
                    "pending",
                    "4242424242424244",
                    "123",
                    Instant.now().plus(Duration.ofHours(1)));
            insertPayment(jdbc, interrupted, "in_progress", "4242424242424243", "123", null);
            bankCharged(jdbc, interrupted);
            insertPayment(jdbc, interruptedUnseen, "in_progress", "4242424242424240", "123", null);
        }

        try (ConfigurableApplicationContext restarted = start("restart.db")) {
            JdbcClient jdbc = restarted.getBean(JdbcClient.class);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                assertThat(statusOf(jdbc, pending)).isEqualTo("authorized");
                assertThat(statusOf(jdbc, interrupted)).isEqualTo("authorized");
                assertThat(statusOf(jdbc, interruptedUnseen)).isEqualTo("authorized");
            });

            for (UUID id : new UUID[] {pending, interrupted, interruptedUnseen}) {
                // BR-001: the bank holds exactly one request, charged once, for each payment ID.
                assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ? AND charged = 1")
                                .param(id.toString())
                                .query(Integer.class)
                                .single())
                        .isEqualTo(1);
                Map<String, Object> row = jdbc.sql("SELECT card_number, cvv FROM payments WHERE id = ?")
                        .param(id.toString())
                        .query()
                        .singleRow();
                assertThat(row.get("card_number")).isNull(); // BR-013
                assertThat(row.get("cvv")).isNull(); // BR-006
            }
        }
    }

    @Test
    void aRestartKeepsTheSameTenRetryLimit() { // AC-015, FR-011
        UUID id = UUID.randomUUID();
        NeverAnswersBank.CALLS.set(0);
        try (ConfigurableApplicationContext seed = SpringApplication.run(
                PaymentGatewayApplication.class,
                "--spring.main.web-application-type=none",
                "--gateway.db.path=" + tempDir.resolve("limit.db"),
                "--gateway.retry.interval=1h")) {
            JdbcClient jdbc = seed.getBean(JdbcClient.class);
            // Card ending in 5 never gets an answer; 9 retries are already used, so the next one is the 10th.
            insertPayment(jdbc, id, "pending", "4242424242424245", "123", Instant.now());
            jdbc.sql("UPDATE payments SET retries = 9 WHERE id = ?")
                    .param(id.toString())
                    .update();
        }

        try (ConfigurableApplicationContext restarted = SpringApplication.run(
                new Class<?>[] {PaymentGatewayApplication.class, NeverAnswersBank.class}, new String[] {
                    "--spring.main.web-application-type=none",
                    "--gateway.db.path=" + tempDir.resolve("limit.db"),
                    "--gateway.retry.interval=100ms"
                })) {
            JdbcClient jdbc = restarted.getBean(JdbcClient.class);
            await().atMost(TIMEOUT)
                    .untilAsserted(() -> assertThat(statusOf(jdbc, id)).isEqualTo("unresolved"));
            // Several more polls: an unresolved payment is final and is not sent again.
            await().pollDelay(Duration.ofMillis(600))
                    .atMost(TIMEOUT)
                    .untilAsserted(
                            () -> assertThat(NeverAnswersBank.CALLS.get()).isEqualTo(1));
            Map<String, Object> row = jdbc.sql("SELECT retries, card_number, cvv FROM payments WHERE id = ?")
                    .param(id.toString())
                    .query()
                    .singleRow();
            assertThat(((Number) row.get("retries")).intValue()).isEqualTo(10);
            assertThat(row.get("card_number")).isNull(); // BR-013
            assertThat(row.get("cvv")).isNull(); // BR-006
        }
    }
}
