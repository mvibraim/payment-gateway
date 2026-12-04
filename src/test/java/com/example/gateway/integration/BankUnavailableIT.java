package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.file.Path;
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

/** An unavailable bank: FR-008, BR-002, BR-011, AC-007 (ADR-0004, ADR-0005). */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BankUnavailableIT {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.db.path", () -> tempDir.resolve("unavailable.db").toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    /** The simulator remembers cards in memory, so each test needs a card number it has never seen. */
    private static String freshCardEndingInTwo() {
        long digits = Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000_000_000_000L;
        return String.format("%015d", digits) + "2";
    }

    private ResultActions submit(String key, String card) throws Exception {
        return mvc.perform(post("/payments")
                .header("X-Merchant-Id", "m-1")
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
						{"cardNumber":"%s","expiryMonth":12,"expiryYear":2030,"cvv":"123","amount":5000,"currency":"USD"}
						""".formatted(card)));
    }

    private int count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }

    private int payments(String key) {
        return jdbc.sql("SELECT COUNT(*) FROM payments WHERE merchant_id = 'm-1' AND request_key = ?")
                .param(key)
                .query(Integer.class)
                .single();
    }

    @Test
    void unavailableBankIsARetryableFailureNotADeclineAndLeavesNoRecord() throws Exception { // AC-007
        String key = UUID.randomUUID().toString();
        int bankRequestsBefore = count("bank_requests");

        submit(key, freshCardEndingInTwo())
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("bank_unavailable"));

        assertThat(payments(key)).isZero(); // BR-011: nothing recorded
        assertThat(count("bank_requests")).isEqualTo(bankRequestsBefore); // no charge
    }

    @Test
    void retryWithTheSameKeyReachesTheBankAndIsChargedOnce() throws Exception { // AC-007, FR-008
        String key = UUID.randomUUID().toString();
        String card = freshCardEndingInTwo();
        submit(key, card).andExpect(status().isServiceUnavailable());

        String id = JsonPath.read(
                submit(key, card)
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.status").value("authorized"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString(),
                "$.id");

        assertThat(payments(key)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ? AND charged = 1")
                        .param(id)
                        .query(Integer.class)
                        .single())
                .isEqualTo(1);

        // A further repeat returns the stored payment and does not charge again (BR-001).
        submit(key, card).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
        assertThat(count("bank_requests")).isEqualTo(1);
    }
}
