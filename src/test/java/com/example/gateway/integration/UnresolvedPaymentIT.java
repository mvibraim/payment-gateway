package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.gateway.Bank;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** A bank that never answers: FR-010 (retry limit), FR-011, BR-002, BR-006, BR-013, AC-011, AC-018. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class UnresolvedPaymentIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.db.path", () -> tempDir.resolve("unresolved.db").toString());
        registry.add("gateway.retry.interval", () -> "50ms"); // NFR-003, short so 10 retries stay fast
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @MockitoSpyBean
    Bank bank;

    private ResultActions submit(String key) throws Exception {
        return mvc.perform(post("/payments")
                .header("X-Merchant-Id", "m-1")
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
						{"cardNumber":"4242424242424245","expiryMonth":12,"expiryYear":2030,"cvv":"123","amount":5000,"currency":"USD"}
						"""));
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

    private int retries(String id) {
        return jdbc.sql("SELECT retries FROM payments WHERE id = ?")
                .param(id)
                .query(Integer.class)
                .single();
    }

    @Test
    void paymentBecomesUnresolvedAfterTheTenthRetryAndNothingMoreIsSent() throws Exception { // AC-011, AC-018
        String key = UUID.randomUUID().toString();
        ResultActions submitted = submit(key);
        submitted
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("pending"));
        String body = submitted.andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(statusOf(id)).isEqualTo("unresolved"));

        // FR-010, A-016: the original attempt plus 10 automatic retries, 11 requests to the bank in all.
        assertThat(retries(id)).isEqualTo(10);
        verify(bank, times(11)).charge(eq(UUID.fromString(id)), any(), anyLong(), any());

        // FR-011: no further retries are sent once it is unresolved.
        Thread.sleep(500);
        assertThat(retries(id)).isEqualTo(10);
        verify(bank, times(11)).charge(eq(UUID.fromString(id)), any(), anyLong(), any());

        // BR-006, BR-013, AC-018: card data is cleared, only the last four digits stay.
        Map<String, Object> row = jdbc.sql("SELECT * FROM payments WHERE id = ?")
                .param(id)
                .query()
                .singleRow();
        assertThat(row.get("card_number")).isNull();
        assertThat(row.get("cvv")).isNull();
        assertThat(row.get("last4")).isEqualTo("4245");
        assertThat(row.get("next_attempt_at")).isNull();

        // BR-002: the bank never declined it, and it was never charged.
        assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ?")
                        .param(id)
                        .query(Integer.class)
                        .single())
                .isZero();

        // FR-011: a repeat with the same key returns "unresolved", never "declined", and doesn't contact the bank.
        submit(key)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("unresolved"));
        verify(bank, times(11)).charge(eq(UUID.fromString(id)), any(), anyLong(), any());
    }
}
