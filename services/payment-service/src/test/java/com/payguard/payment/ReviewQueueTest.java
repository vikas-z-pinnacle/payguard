package com.payguard.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.payment.application.ReviewService;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Manual fraud review: queue for ops, approve = capture, reject = void, auto-reject after the window. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReviewQueueTest {

    private static final String REVIEW = """
            {"decision":"REVIEW","score":72,"reasons":["high_amount_new_card"],"degraded":false,"model_version":"logistic-reference-1","latency_micros":900}""";
    private static final String OPS = TestKeys.dashboardToken("ops-analyst-7", TestKeys.PLATFORM, List.of("OPS_ANALYST"));

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PaymentTestSupport.properties(r, true);
        r.add("payguard.payment.review.auto-reject-after", () -> "2s"); // 24 h in production
    }

    @Autowired TestRestTemplate http;
    @Autowired ReviewService reviews;
    private final ObjectMapper json = new ObjectMapper();
    private UUID merchant;
    private static boolean warmedUp;

    @BeforeEach
    void setUp() throws Exception {
        PaymentTestSupport.stubFraud(REVIEW, 0);
        merchant = PaymentTestSupport.newMerchant(false);
        if (!warmedUp) {
            // The fraud call has a 150 ms budget (ADR-0016); a cold JVM can miss it once and the fallback
            // policy (correctly) decides instead. Warm the path up before asserting on fraud outcomes.
            UUID real = merchant;
            merchant = PaymentTestSupport.newMerchant(false); // a throwaway merchant, so the queue under test stays clean
            for (int i = 0; i < 3; i++) post(1_000);
            merchant = real;
            warmedUp = true;
        }
    }

    @Test
    void opsSeeTheQueueAndApprovingCapturesExactlyOnce() throws Exception {
        String paymentId = createUnderReview(12_000);

        JsonNode queue = call(HttpMethod.GET, "/dashboard/v1/reviews?merchant_id=" + merchant, OPS, null, 200);
        assertThat(queue.get("data")).singleElement().satisfies(row -> {
            OpenApiContract.assertMatches("dashboard/dashboard-v1.yaml", "TransactionRow", row);
            assertThat(row.get("payment_id").asText()).isEqualTo(paymentId);
            assertThat(row.get("fraud_score").asInt()).isEqualTo(72);
        });

        JsonNode approved = call(HttpMethod.POST, "/dashboard/v1/reviews/" + paymentId + "/decision", OPS,
                "{\"decision\":\"approve\",\"note\":\"customer verified by phone\"}", 200);
        OpenApiContract.assertMatches("dashboard/dashboard-v1.yaml", "TransactionRow", approved);
        assertThat(approved.get("status").asText()).isEqualTo("captured");
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM outbox WHERE event_type = 'PaymentCaptured' AND aggregate_id = ?",
                id(paymentId))).isEqualTo(1);

        JsonNode again = call(HttpMethod.POST, "/dashboard/v1/reviews/" + paymentId + "/decision", OPS,
                "{\"decision\":\"reject\",\"note\":\"changed my mind\"}", 409);
        assertThat(again.get("code").asText()).isEqualTo("review_already_decided");
        assertThat(call(HttpMethod.GET, "/dashboard/v1/reviews?merchant_id=" + merchant, OPS, null, 200).get("data")).isEmpty();
    }

    @Test
    void rejectingVoidsAndMerchantsCannotUseTheQueue() throws Exception {
        String paymentId = createUnderReview(8_000);
        String merchantUser = TestKeys.dashboardToken("admin-1", merchant, List.of("MERCHANT_ADMIN"));
        assertThat(call(HttpMethod.GET, "/dashboard/v1/reviews", merchantUser, null, 403).get("code").asText()).isEqualTo("ops_only");
        call(HttpMethod.POST, "/dashboard/v1/reviews/" + paymentId + "/decision", OPS, "{\"decision\":\"reject\",\"note\":\"x\"}", 400);

        JsonNode rejected = call(HttpMethod.POST, "/dashboard/v1/reviews/" + paymentId + "/decision", OPS,
                "{\"decision\":\"reject\",\"note\":\"card reported stolen\"}", 200);
        assertThat(rejected.get("status").asText()).isEqualTo("canceled");
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM outbox WHERE event_type = 'PaymentCanceled' AND aggregate_id = ?",
                id(paymentId))).isEqualTo(1);
    }

    @Test
    void undecidedReviewsAreRejectedAutomaticallyAfterTheWindow() throws Exception {
        String paymentId = createUnderReview(3_000);
        Thread.sleep(2_500);
        assertThat(reviews.autoRejectExpired(500)).isGreaterThanOrEqualTo(1);
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM payments WHERE id = ? AND status = 'CANCELED' AND cancel_reason = 'review_expired'",
                id(paymentId))).isEqualTo(1);
    }

    private String createUnderReview(long amount) throws Exception {
        ResponseEntity<String> r = post(amount);
        JsonNode p = json.readTree(r.getBody());
        assertThat(p.get("status").asText()).as(r.getBody()).isEqualTo("requires_review");
        return p.get("id").asText();
    }

    private ResponseEntity<String> post(long amount) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(TestKeys.merchantToken(merchant, List.of("payments:write", "read")));
        h.set("Idempotency-Key", PaymentTestSupport.key());
        return http.postForEntity("/v1/payments",
                new HttpEntity<>(PaymentTestSupport.paymentBody(amount, "automatic", "tok_" + UUID.randomUUID()), h), String.class);
    }

    private JsonNode call(HttpMethod method, String path, String token, String body, int expected) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        if (body != null) h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = http.exchange(path, method, new HttpEntity<>(body, h), String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(expected);
        return json.readTree(r.getBody());
    }

    private static UUID id(String paymentId) {
        return com.payguard.common.db.ApiIds.decode("pay", paymentId).orElseThrow();
    }
}
