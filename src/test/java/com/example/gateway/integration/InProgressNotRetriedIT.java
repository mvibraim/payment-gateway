package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The retry job leaves a payment that is {@code in_progress} alone while its first bank call runs: BR-001, FR-012,
 * AC-021 (ADR-0005).
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class InProgressNotRetriedIT {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.db.path", () -> tempDir.resolve("in-progress.db").toString());
        registry.add("gateway.retry.interval", () -> "50ms");
    }

    @Autowired
    JdbcClient jdbc;

    @Test
    void aPaymentInProgressIsNotSentToTheBankByThePoll() { // AC-021
        UUID id = UUID.randomUUID();
        jdbc.sql("""
				INSERT INTO payments (id, merchant_id, last4, expiry_month, expiry_year, amount, currency, status,
				                      created_at, request_key, fingerprint, card_number, cvv, retries)
				VALUES (?, 'm-1', '4240', 12, 2030, 5000, 'USD', 'in_progress', ?, ?, 'f', '4242424242424240', '123', 0)
				""")
                .params(
                        id.toString(),
                        Instant.now().toString(),
                        UUID.randomUUID().toString())
                .update();

        // Several polls go by (50 ms interval); each must skip the row.
        await().pollDelay(Duration.ofMillis(600)).atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(jdbc.sql("SELECT status FROM payments WHERE id = ?")
                            .param(id.toString())
                            .query(String.class)
                            .single())
                    .isEqualTo("in_progress");
            assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ?")
                            .param(id.toString())
                            .query(Integer.class)
                            .single())
                    .isZero();
        });
    }
}
