package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * A database failure while storing the bank's answer to an automatic retry is not a failed retry: BR-016, BR-015,
 * FR-010, FR-011, AC-022 (ADR-0004, ADR-0005).
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StoreAnswerFailureIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String BLOCKED_CARD = "4242424242424244";
    private static final String OTHER_CARD = "4111111111111114";

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.db.path", () -> tempDir.resolve("store-answer.db").toString());
        registry.add("gateway.retry.interval", () -> "50ms"); // NFR-003, short so several polls pass quickly
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    private String submit(String card) throws Exception {
        ResultActions submitted = mvc.perform(post("/payments")
                .header("X-Merchant-Id", "m-1")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"cardNumber\":\"" + card + "\",\"expiryMonth\":12,\"expiryYear\":2030,"
                        + "\"cvv\":\"123\",\"amount\":5000,\"currency\":\"USD\"}"));
        submitted
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("pending"));
        return JsonPath.read(submitted.andReturn().getResponse().getContentAsString(), "$.id");
    }

    private String statusOf(String id) throws Exception {
        return JsonPath.read(
                mvc.perform(get("/payments/" + id).header("X-Merchant-Id", "m-1"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString(),
                "$.status");
    }

    private Map<String, Object> row(String id) {
        return jdbc.sql("SELECT * FROM payments WHERE id = ?").param(id).query().singleRow();
    }

    @Test
    void anAnswerThatCannotBeStoredLeavesThePaymentPendingAndUncounted() throws Exception { // AC-022
        // Storing a definite answer for the first card fails. The two cards differ in their last four digits, so the
        // trigger can exist before either is submitted (the first retry is due 50 ms after a submit).
        jdbc.sql("""
				CREATE TRIGGER block_answer BEFORE UPDATE ON payments
				WHEN OLD.last4 = '4244' AND NEW.status IN ('authorized', 'declined')
				BEGIN SELECT RAISE(ABORT, 'test'); END
				""").update();

        String blocked = submit(BLOCKED_CARD);
        String other = submit(OTHER_CARD);

        // Other pending payments still complete.
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(statusOf(other)).isEqualTo("authorized"));

        // Over several polls it stays pending, and none of them counts as a retry (BR-016), even though more than
        // 10 polls go by, which would make it unresolved if they counted (FR-011).
        await().pollDelay(Duration.ofSeconds(1)).atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(statusOf(blocked)).isEqualTo("pending");
            assertThat(((Number) row(blocked).get("retries")).intValue()).isZero();
        });

        // Once storing works again, it reaches the bank's result, charged once.
        jdbc.sql("DROP TRIGGER block_answer").update();
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(statusOf(blocked)).isEqualTo("authorized"));

        Map<String, Object> done = row(blocked);
        assertThat(done.get("card_number")).isNull();
        assertThat(done.get("cvv")).isNull();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ? AND charged = 1")
                        .param(blocked)
                        .query(Integer.class)
                        .single())
                .isEqualTo(1);
    }
}
