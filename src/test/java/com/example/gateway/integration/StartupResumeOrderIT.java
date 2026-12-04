package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.gateway.PaymentGatewayApplication;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.TaskScheduler;

/**
 * Left-over payments are resumed before the retry job is scheduled: FR-012, BR-001, AC-015, AC-021, AC-023 (ADR-0005).
 * A recording scheduler never runs the job, so the test sees the database exactly as it was when the job was
 * scheduled. Against code that resumed on the job's first poll, the row would still be {@code in_progress} then.
 */
class StartupResumeOrderIT {

    /** Row state seen when a task was scheduled. */
    record Seen(String status, String nextAttemptAt) {}

    /** A {@code TaskScheduler} that records what the database looked like at each scheduling and runs nothing. */
    @Configuration
    static class RecordingScheduler {
        static final List<Seen> SCHEDULED = new CopyOnWriteArrayList<>();
        static volatile String dbUrl;
        static volatile String paymentId;

        @Bean
        TaskScheduler recordingScheduler() {
            ScheduledFuture<?> future = (ScheduledFuture<?>) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ScheduledFuture.class}, (p, m, a) -> {
                        Class<?> type = m.getReturnType();
                        if (type == boolean.class) {
                            return false;
                        }
                        return type == long.class || type == int.class ? 0 : null;
                    });
            return (TaskScheduler) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {TaskScheduler.class}, (p, m, a) -> {
                        if (m.getName().startsWith("schedule")) {
                            SCHEDULED.add(readRow());
                            return future;
                        }
                        return m.getReturnType() == boolean.class ? false : null;
                    });
        }

        /** A plain JDBC connection to the file, not the application's one-connection pool. */
        private static Seen readRow() {
            try (Connection c = DriverManager.getConnection(dbUrl);
                    PreparedStatement s =
                            c.prepareStatement("SELECT status, next_attempt_at FROM payments WHERE id = ?")) {
                s.setString(1, paymentId);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? new Seen(rs.getString(1), rs.getString(2)) : new Seen("missing", null);
                }
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @TempDir
    Path tempDir;

    @Test
    void anInProgressPaymentIsPendingAndDueBeforeTheRetryJobIsScheduled() { // AC-023, AC-021
        Path db = tempDir.resolve("order.db");
        UUID id = UUID.randomUUID();

        // A first run only creates the schema; this stands in for the crashed gateway.
        try (ConfigurableApplicationContext seed = SpringApplication.run(
                PaymentGatewayApplication.class,
                "--spring.main.web-application-type=none",
                "--gateway.db.path=" + db,
                "--gateway.retry.interval=1h")) {
            seed.getBean(JdbcClient.class)
                    .sql("""
							INSERT INTO payments (id, merchant_id, last4, expiry_month, expiry_year, amount, currency,
							                      status, created_at, request_key, fingerprint, card_number, cvv, retries)
							VALUES (?, 'm-1', '4240', 12, 2030, 5000, 'USD', 'in_progress', ?, ?, 'f',
							        '4242424242424240', '123', 0)
							""")
                    .params(
                            id.toString(),
                            Instant.now().toString(),
                            UUID.randomUUID().toString())
                    .update();
        }

        RecordingScheduler.SCHEDULED.clear();
        RecordingScheduler.dbUrl = "jdbc:sqlite:" + db;
        RecordingScheduler.paymentId = id.toString();
        try (ConfigurableApplicationContext restarted = SpringApplication.run(
                new Class<?>[] {PaymentGatewayApplication.class, RecordingScheduler.class}, new String[] {
                    "--spring.main.web-application-type=none", "--gateway.db.path=" + db, "--gateway.retry.interval=1h"
                })) {
            // The retry job reached the scheduler, and the row was already resumed when it did.
            List<Seen> seen = new ArrayList<>(RecordingScheduler.SCHEDULED);
            assertThat(seen).isNotEmpty();
            for (Seen s : seen) {
                assertThat(s.status()).isEqualTo("pending");
                assertThat(Instant.parse(s.nextAttemptAt())).isBeforeOrEqualTo(Instant.now());
            }

            // Nothing ran the job, so the payment is still pending and the bank has never seen it.
            JdbcClient jdbc = restarted.getBean(JdbcClient.class);
            assertThat(jdbc.sql("SELECT status FROM payments WHERE id = ?")
                            .param(id.toString())
                            .query(String.class)
                            .single())
                    .isEqualTo("pending");
            assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ?")
                            .param(id.toString())
                            .query(Integer.class)
                            .single())
                    .isZero();
        }
    }
}
