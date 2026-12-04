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

/** Automatic retries of pending payments: FR-009, FR-010, BR-001, BR-006, BR-013, AC-008, AC-009, AC-018. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AutomaticRetryIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.db.path", () -> tempDir.resolve("retry.db").toString());
        registry.add("gateway.retry.interval", () -> "100ms"); // NFR-003, short so the tests stay fast
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    private ResultActions submit(String card, String cvv) throws Exception {
        return mvc.perform(post("/payments")
                .header("X-Merchant-Id", "m-1")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
						{"cardNumber":"%s","expiryMonth":12,"expiryYear":2030,"cvv":"%s","amount":5000,"currency":"USD"}
						""".formatted(card, cvv)));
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

    private void awaitFinal(String id, String expected) {
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(statusOf(id)).isEqualTo(expected));
    }

    private void assertChargedOnce(String id) {
        assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ?")
                        .param(id)
                        .query(Integer.class)
                        .single())
                .isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ? AND charged = 1")
                        .param(id)
                        .query(Integer.class)
                        .single())
                .isEqualTo(1);
    }

    private void assertCardDataCleared(String id) {
        Map<String, Object> row = jdbc.sql("SELECT * FROM payments WHERE id = ?")
                .param(id)
                .query()
                .singleRow();
        assertThat(row.get("card_number")).isNull(); // BR-013
        assertThat(row.get("cvv")).isNull(); // BR-006
        assertThat(row.get("last4")).isNotNull();
    }

    @Test
    void lostReplyBecomesAuthorizedAfterTheAutomaticRetryAndIsChargedOnce() throws Exception { // AC-008
        ResultActions submitted = submit("4242424242424243", "123");
        submitted
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("pending"));
        String id = JsonPath.read(submitted.andReturn().getResponse().getContentAsString(), "$.id");

        awaitFinal(id, "authorized");

        assertChargedOnce(id); // the retry carried the same payment ID, so the bank didn't charge again (BR-001)
        assertCardDataCleared(id); // AC-018
        assertThat(jdbc.sql("SELECT retries FROM payments WHERE id = ?")
                        .param(id)
                        .query(Integer.class)
                        .single())
                .isEqualTo(1); // FR-010: the retry was counted
    }

    @Test
    void requestTheBankNeverReceivedIsProcessedOnceByTheRetry() throws Exception { // AC-009
        ResultActions submitted = submit("4242424242424244", "123");
        submitted
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("pending"));
        String id = JsonPath.read(submitted.andReturn().getResponse().getContentAsString(), "$.id");

        awaitFinal(id, "authorized");

        assertChargedOnce(id);
        assertCardDataCleared(id);
    }

    @Test
    void paymentWithADefiniteAnswerNeverHoldsCardData() throws Exception { // AC-018
        for (String card : new String[] {"4242424242424240", "4242424242424241"}) {
            String id =
                    JsonPath.read(submit(card, "123").andReturn().getResponse().getContentAsString(), "$.id");
            assertCardDataCleared(id);
        }
    }
}
