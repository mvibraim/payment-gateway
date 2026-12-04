package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.file.Path;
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
 * An unknown bank outcome makes the payment pending: FR-009, BR-002, AC-008 (first half), AC-010. The retry interval is
 * an hour, so no automatic retry runs while these tests look at the pending payment (ADR-0005).
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PendingPaymentIT {

    private static final String CARD_REPLY_LOST = "4242424242424243";
    private static final String CARD_NEVER_RECEIVED = "4242424242424244";

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.db.path", () -> tempDir.resolve("pending.db").toString());
        registry.add("gateway.retry.interval", () -> "1h");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    private ResultActions submit(String key, String card, String cvv) throws Exception {
        return mvc.perform(post("/payments")
                .header("X-Merchant-Id", "m-1")
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
						{"cardNumber":"%s","expiryMonth":12,"expiryYear":2030,"cvv":"%s","amount":5000,"currency":"USD"}
						""".formatted(card, cvv)));
    }

    private String idOf(ResultActions actions) throws Exception {
        return JsonPath.read(actions.andReturn().getResponse().getContentAsString(), "$.id");
    }

    private int bankRequests(String paymentId) {
        return jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ?")
                .param(paymentId)
                .query(Integer.class)
                .single();
    }

    @Test
    void lostReplyIsPendingNeverDeclinedAndTheCardWasCharged() throws Exception { // AC-008, FR-009, BR-002
        String id = idOf(submit(UUID.randomUUID().toString(), CARD_REPLY_LOST, "123")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("pending"))
                .andExpect(jsonPath("$.card.last4").value("4243")));

        mvc.perform(get("/payments/" + id).header("X-Merchant-Id", "m-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("pending"));
        // The bank did charge: only its reply was lost (ADR-0004).
        assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ? AND charged = 1")
                        .param(id)
                        .query(Integer.class)
                        .single())
                .isEqualTo(1);
    }

    @Test
    void requestTheBankNeverReceivedIsPendingWithNothingCharged() throws Exception { // AC-009, FR-009
        String id = idOf(submit(UUID.randomUUID().toString(), CARD_NEVER_RECEIVED, "123")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("pending")));

        assertThat(bankRequests(id)).isZero();
    }

    @Test
    void repeatWhilePendingReturnsThePendingPaymentWithoutAnotherBankRequest() throws Exception { // AC-010, FR-005
        String key = UUID.randomUUID().toString();
        String id = idOf(submit(key, CARD_REPLY_LOST, "123").andExpect(status().isAccepted()));
        int before = bankRequests(id);

        submit(key, CARD_REPLY_LOST, "123")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("pending"));

        assertThat(bankRequests(id)).isEqualTo(before); // BR-001
    }

    @Test
    void pendingPaymentKeepsTheCardDataOnlyInTheDatabase() throws Exception { // BR-006, BR-013, AC-012
        String key = UUID.randomUUID().toString();
        ResultActions result = submit(key, CARD_REPLY_LOST, "987").andExpect(status().isAccepted());
        String id = idOf(result);
        String body = result.andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(CARD_REPLY_LOST).doesNotContain("987").doesNotContain("cvv");

        // The retry needs the full number and CVV, so they stay until the payment is final (ADR-0005).
        Map<String, Object> row = jdbc.sql("SELECT card_number, cvv, retries FROM payments WHERE id = ?")
                .param(id)
                .query()
                .singleRow();
        assertThat(row.get("card_number")).isEqualTo(CARD_REPLY_LOST);
        assertThat(row.get("cvv")).isEqualTo("987");

        String retrieved = mvc.perform(get("/payments/" + id).header("X-Merchant-Id", "m-1"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(retrieved)
                .doesNotContain(CARD_REPLY_LOST)
                .doesNotContain("987")
                .doesNotContain("cvv");
    }
}
