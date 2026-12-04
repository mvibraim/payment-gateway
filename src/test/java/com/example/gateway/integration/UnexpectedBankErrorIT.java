package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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

/** A bank that throws an unexpected error: BR-015, BR-002, BR-006, FR-007, FR-010, FR-011, AC-020. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class UnexpectedBankErrorIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String BROKEN_CARD = "4242424242424240";
    private static final String OTHER_CARD = "4242424242424244";

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.db.path", () -> tempDir.resolve("unexpected.db").toString());
        registry.add("gateway.retry.interval", () -> "50ms"); // NFR-003, short so 10 retries stay fast
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @MockitoSpyBean
    Bank bank;

    private ResultActions submit(String key, String card) throws Exception {
        return mvc.perform(post("/payments")
                .header("X-Merchant-Id", "m-1")
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"cardNumber\":\"" + card + "\",\"expiryMonth\":12,\"expiryYear\":2030,"
                        + "\"cvv\":\"123\",\"amount\":5000,\"currency\":\"USD\"}"));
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

    @Test
    void unexpectedErrorIsPendingThenUnresolvedAndDoesNotBlockOtherPayments() throws Exception { // AC-020
        doThrow(new IllegalStateException("boom")).when(bank).charge(any(), eq(BROKEN_CARD), anyLong(), any());

        // BR-015, BR-002: 202 pending, never 500 or declined.
        ResultActions submitted = submit(UUID.randomUUID().toString(), BROKEN_CARD);
        submitted
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("pending"));
        String id = JsonPath.read(submitted.andReturn().getResponse().getContentAsString(), "$.id");

        // While it keeps failing, a later payment still gets its result (the retry cycle isn't aborted).
        ResultActions other = submit(UUID.randomUUID().toString(), OTHER_CARD);
        other.andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("pending"));
        String otherId = JsonPath.read(other.andReturn().getResponse().getContentAsString(), "$.id");
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(statusOf(otherId)).isEqualTo("authorized"));

        // FR-010, FR-011: 10 automatic retries, 11 bank calls, then unresolved.
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(statusOf(id)).isEqualTo("unresolved"));
        verify(bank, times(11)).charge(eq(UUID.fromString(id)), eq(BROKEN_CARD), anyLong(), any());

        // BR-006, BR-013: card data cleared.
        Map<String, Object> row = jdbc.sql("SELECT * FROM payments WHERE id = ?")
                .param(id)
                .query()
                .singleRow();
        assertThat(row.get("card_number")).isNull();
        assertThat(row.get("cvv")).isNull();
        assertThat(row.get("last4")).isEqualTo("4240");
        assertThat(((Number) row.get("retries")).intValue()).isEqualTo(10);
    }
}
