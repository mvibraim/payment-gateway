package com.example.gateway.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.test.web.servlet.MvcResult;

/** Request keys and repeated payments: FR-005, FR-006, FR-007, FR-013, BR-001, BR-010, BR-014 (ADR-0003, ADR-0005). */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RequestKeyIT {

    private static final String CARD_AUTHORIZED = "4242424242424240";
    private static final String CARD_SLOW = "4242424242424246";

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.db.path", () -> tempDir.resolve("keys.db").toString());
        registry.add("bank.slow-delay", () -> "1s");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    private static String body(String card, long amount, String cvv) {
        return """
				{"cardNumber":"%s","expiryMonth":12,"expiryYear":2030,"cvv":"%s","amount":%d,"currency":"USD"}
				""".formatted(card, cvv, amount);
    }

    private MvcResult submit(String merchant, String key, String json) throws Exception {
        var request = post("/payments")
                .header("X-Merchant-Id", merchant)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json);
        if (key != null) {
            request = request.header("Idempotency-Key", key);
        }
        return mvc.perform(request).andReturn();
    }

    private static String idOf(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private int bankRequests(String paymentId) {
        return jdbc.sql("SELECT COUNT(*) FROM bank_requests WHERE payment_id = ?")
                .param(paymentId)
                .query(Integer.class)
                .single();
    }

    private int charges() {
        return jdbc.sql("SELECT COALESCE(SUM(charged), 0) FROM bank_requests")
                .query(Integer.class)
                .single();
    }

    private int payments(String merchant, String key) {
        return jdbc.sql("SELECT COUNT(*) FROM payments WHERE merchant_id = ? AND request_key = ?")
                .params(merchant, key)
                .query(Integer.class)
                .single();
    }

    @Test
    void repeatWithSameKeyAndDetailsReturnsTheOriginalPaymentWithoutChargingAgain() throws Exception { // AC-004
        String key = UUID.randomUUID().toString();
        MvcResult first = submit("m-1", key, body(CARD_AUTHORIZED, 5000, "123"));
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        String id = idOf(first);

        mvc.perform(post("/payments")
                        .header("X-Merchant-Id", "m-1")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(CARD_AUTHORIZED, 5000, "123")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("authorized"));

        assertThat(bankRequests(id)).isEqualTo(1);
        assertThat(payments("m-1", key)).isEqualTo(1);
        Integer charged = jdbc.sql("SELECT charged FROM bank_requests WHERE payment_id = ?")
                .param(id)
                .query(Integer.class)
                .single();
        assertThat(charged).isEqualTo(1);
    }

    @Test
    void repeatOfADeclinedPaymentStaysDeclined() throws Exception {
        String key = UUID.randomUUID().toString();
        String card = "4242424242424241";
        String id = idOf(submit("m-1", key, body(card, 5000, "123")));
        mvc.perform(post("/payments")
                        .header("X-Merchant-Id", "m-1")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(card, 5000, "123")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("declined"));
        assertThat(bankRequests(id)).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentDetailsIsRejectedAndTheOriginalIsUnchanged() throws Exception { // AC-005
        String key = UUID.randomUUID().toString();
        String id = idOf(submit("m-1", key, body(CARD_AUTHORIZED, 5000, "123")));
        int banked = jdbc.sql("SELECT COUNT(*) FROM bank_requests")
                .query(Integer.class)
                .single();

        mvc.perform(post("/payments")
                        .header("X-Merchant-Id", "m-1")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(CARD_AUTHORIZED, 8000, "123")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("key_reused"));

        mvc.perform(get("/payments/" + id).header("X-Merchant-Id", "m-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.amount").value(5000))
                .andExpect(jsonPath("$.status").value("authorized"));
        assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests")
                        .query(Integer.class)
                        .single())
                .isEqualTo(banked);
        assertThat(payments("m-1", key)).isEqualTo(1);
    }

    @Test
    void sameKeyWithADifferentCardIsRejected() throws Exception {
        String key = UUID.randomUUID().toString();
        submit("m-1", key, body(CARD_AUTHORIZED, 5000, "123"));
        mvc.perform(post("/payments")
                        .header("X-Merchant-Id", "m-1")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("5555555555554444", 5000, "123")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("key_reused"));
    }

    @Test
    void sameKeyFromTwoMerchantsCreatesTwoPayments() throws Exception { // AC-014
        String key = UUID.randomUUID().toString();
        String idA = idOf(submit("m-a", key, body(CARD_AUTHORIZED, 5000, "123")));
        MvcResult b = submit("m-b", key, body(CARD_AUTHORIZED, 5000, "123"));
        assertThat(b.getResponse().getStatus()).isEqualTo(201);
        String idB = idOf(b);

        assertThat(idB).isNotEqualTo(idA);
        assertThat(bankRequests(idA)).isEqualTo(1);
        assertThat(bankRequests(idB)).isEqualTo(1);
        mvc.perform(get("/payments/" + idA).header("X-Merchant-Id", "m-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("authorized"));
    }

    @Test
    void sameKeyWithADifferentCvvReturnsTheOriginalPayment() throws Exception { // AC-019
        String key = UUID.randomUUID().toString();
        String id = idOf(submit("m-1", key, body(CARD_AUTHORIZED, 5000, "123")));
        MvcResult again = submit("m-1", key, body(CARD_AUTHORIZED, 5000, "999"));
        assertThat(again.getResponse().getStatus()).isEqualTo(200);
        assertThat(idOf(again)).isEqualTo(id);
        assertThat(bankRequests(id)).isEqualTo(1);
    }

    @Test
    void missingKeyAndShortCvvAreBothReportedAndNothingReachesTheBank() throws Exception { // AC-016
        int banked = jdbc.sql("SELECT COUNT(*) FROM bank_requests")
                .query(Integer.class)
                .single();
        int recorded =
                jdbc.sql("SELECT COUNT(*) FROM payments").query(Integer.class).single();

        mvc.perform(post("/payments")
                        .header("X-Merchant-Id", "m-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(CARD_AUTHORIZED, 5000, "12")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors.length()").value(2))
                .andExpect(jsonPath("$.errors[?(@.field=='Idempotency-Key')]").exists())
                .andExpect(jsonPath("$.errors[?(@.field=='cvv')]").exists());

        assertThat(jdbc.sql("SELECT COUNT(*) FROM bank_requests")
                        .query(Integer.class)
                        .single())
                .isEqualTo(banked);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM payments")
                        .query(Integer.class)
                        .single())
                .isEqualTo(recorded);
    }

    @Test
    void emptyAndTooLongKeysAreRejectedAndA255CharacterKeyIsAccepted() throws Exception { // FR-013
        assertThat(submit("m-1", "", body(CARD_AUTHORIZED, 5000, "123"))
                        .getResponse()
                        .getStatus())
                .isEqualTo(422);
        assertThat(submit("m-1", "k".repeat(256), body(CARD_AUTHORIZED, 5000, "123"))
                        .getResponse()
                        .getStatus())
                .isEqualTo(422);
        assertThat(submit("m-1", "k".repeat(255), body(CARD_AUTHORIZED, 5000, "123"))
                        .getResponse()
                        .getStatus())
                .isEqualTo(201);
    }

    @Test
    void storedPaymentHoldsTheKeyAndAFingerprintThatIsNotTheCardNumber() throws Exception {
        String key = UUID.randomUUID().toString();
        String id = idOf(submit("m-1", key, body(CARD_AUTHORIZED, 5000, "123")));
        var row = jdbc.sql("SELECT request_key, fingerprint FROM payments WHERE id = ?")
                .param(id)
                .query()
                .singleRow();
        assertThat(row.get("request_key")).isEqualTo(key);
        assertThat(String.valueOf(row.get("fingerprint")))
                .matches("[0-9a-f]{64}")
                .doesNotContain(CARD_AUTHORIZED);
    }

    @Test
    void duplicateArrivingWhileTheOriginalIsProcessingGetsInProgressAndIsChargedOnce() throws Exception { // AC-006
        String key = UUID.randomUUID().toString();
        int chargesBefore = charges();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<MvcResult> call = () -> {
                start.await();
                return submit("m-slow", key, body(CARD_SLOW, 5000, "123"));
            };
            Future<MvcResult> one = pool.submit(call);
            Future<MvcResult> two = pool.submit(call);
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            List<MvcResult> results = List.of(one.get(), two.get());
            for (MvcResult r : results) {
                statuses.add(r.getResponse().getStatus());
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
            MvcResult conflict = results.stream()
                    .filter(r -> r.getResponse().getStatus() == 409)
                    .findFirst()
                    .orElseThrow();
            assertThat(conflict.getResponse().getContentAsString()).contains("in_progress");
        } finally {
            pool.shutdownNow();
        }

        assertThat(payments("m-slow", key)).isEqualTo(1);
        String id = jdbc.sql("SELECT id FROM payments WHERE merchant_id = 'm-slow' AND request_key = ?")
                .param(key)
                .query(String.class)
                .single();
        await().untilAsserted(() -> assertThat(jdbc.sql("SELECT status FROM payments WHERE id = ?")
                        .param(id)
                        .query(String.class)
                        .single())
                .isEqualTo("authorized"));
        assertThat(bankRequests(id)).isEqualTo(1);
        assertThat(charges()).isEqualTo(chargesBefore + 1);

        mvc.perform(post("/payments")
                        .header("X-Merchant-Id", "m-slow")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(CARD_SLOW, 5000, "123")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("authorized"));
    }
}
