package com.payguard.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.payguard.payment.PaymentTestSupport.FRAUD;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.payguard.common.db.ApiIds;
import com.payguard.payment.adapter.out.acquirer.SimulatedAcquirer;
import com.payguard.payment.application.PaymentOperations;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeAll;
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

/**
 * Payment API end to end: real PostgreSQL (as payment_app: RLS, grants, constraints) and Redis,
 * WireMock as fraud-service, the acquirer simulator. Responses are validated against the public
 * spec; fraud requests and stubs against the internal spec (consumer side of the contract).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentApiIntegrationTest {

    private static final String PUBLIC = "public/payguard-v1.yaml";
    private static final String FRAUD_SPEC = "internal/fraud-internal-v1.yaml";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PaymentTestSupport.properties(r, true);
    }

    @Autowired TestRestTemplate http;
    @Autowired SimulatedAcquirer acquirer;
    @Autowired PaymentOperations operations;
    private final ObjectMapper json = new ObjectMapper();
    private UUID merchant;

    @BeforeAll
    static void stubsHonourTheProviderContract() throws Exception {
        OpenApiContract.assertMatches(FRAUD_SPEC, "ScoreResponse", new ObjectMapper().readTree(PaymentTestSupport.APPROVE_RESPONSE));
    }

    @BeforeEach
    void setUp() throws Exception {
        PaymentTestSupport.stubFraud(PaymentTestSupport.APPROVE_RESPONSE, 0);
        merchant = PaymentTestSupport.newMerchant(false);
    }

    @Test
    void happyPathCapturesAndWritesOutcomeAndCaptureEvents() throws Exception {
        ResponseEntity<String> r = post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(4_999, "automatic", "tok_a"));

        assertThat(r.getStatusCode().value()).isEqualTo(201);
        JsonNode p = json.readTree(r.getBody());
        OpenApiContract.assertMatches(PUBLIC, "Payment", p);
        assertThat(p.get("status").asText()).isEqualTo("captured");
        assertThat(p.get("amount_captured").asLong()).isEqualTo(4_999);
        assertThat(p.at("/risk/decision").asText()).isEqualTo("approve");
        assertThat(r.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");

        UUID id = ApiIds.decode(ApiIds.PAYMENT, p.get("id").asText()).orElseThrow();
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM outbox WHERE aggregate_id = ? AND event_type = 'PaymentAuthorized'", id)).isEqualTo(1);
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM outbox WHERE aggregate_id = ? AND event_type = 'PaymentCaptured'", id)).isEqualTo(1);
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM payment_status_history WHERE payment_id = ?", id)).isEqualTo(2);

        // Consumer side of the fraud contract: what we sent matches the provider's spec, and PII is hashed.
        LoggedRequest sent = FRAUD.findAll(postRequestedFor(urlEqualTo("/internal/v1/scores"))).getFirst();
        JsonNode scoreRequest = json.readTree(sent.getBodyAsString());
        OpenApiContract.assertMatches(FRAUD_SPEC, "ScoreRequest", scoreRequest);
        assertThat(scoreRequest.get("customer_email_hash").asText()).hasSize(64).doesNotContain("@");
        assertThat(sent.getBodyAsString()).doesNotContain("203.0.113.7");
    }

    @Test
    void fraudDeclineNeverReachesTheAcquirer() throws Exception {
        PaymentTestSupport.stubFraud("""
                {"decision":"DECLINE","score":93,"reasons":[{"code":"velocity_cards_per_ip_10m","points":45,"detail":"6 cards"}],
                 "degraded":false,"model_version":"m1","latency_micros":900}""", 0);
        int before = acquirer.authorizeCalls();

        JsonNode p = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(4_999, "automatic", "tok_b")).getBody());

        OpenApiContract.assertMatches(PUBLIC, "Payment", p);
        assertThat(p.get("status").asText()).isEqualTo("declined");
        assertThat(p.get("decline_code").asText()).isEqualTo("fraud_declined");
        assertThat(acquirer.authorizeCalls()).isEqualTo(before);
    }

    @Test
    void fraudTimeoutAppliesTheMerchantFallbackPolicy() throws Exception {
        PaymentTestSupport.stubFraud(PaymentTestSupport.APPROVE_RESPONSE, 1_000);   // beyond the 150 ms timeout

        JsonNode small = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(5_000, "automatic", "tok_c")).getBody());
        JsonNode large = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(50_000, "automatic", "tok_d")).getBody());

        assertThat(small.get("status").asText()).isEqualTo("captured");
        assertThat(small.at("/risk/unscored").asBoolean()).isTrue();
        assertThat(large.get("status").asText()).isEqualTo("declined");
        assertThat(large.get("decline_code").asText()).isEqualTo("risk_unavailable");
    }

    @Test
    void retriesReplayTheOriginalAndADifferentBodyIsRejected() throws Exception {
        String key = PaymentTestSupport.key();
        String body = PaymentTestSupport.paymentBody(4_999, "automatic", "tok_e");
        JsonNode first = json.readTree(post("/v1/payments", key, body).getBody());

        ResponseEntity<String> retry = post("/v1/payments", key, body);
        assertThat(json.readTree(retry.getBody()).get("id").asText()).isEqualTo(first.get("id").asText());
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");

        ResponseEntity<String> different = post("/v1/payments", key, PaymentTestSupport.paymentBody(5_999, "automatic", "tok_e"));
        assertThat(different.getStatusCode().value()).isEqualTo(422);
        assertThat(json.readTree(different.getBody()).get("code").asText()).isEqualTo("idempotency_key_reused");
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM payments WHERE merchant_id = ?", merchant)).isEqualTo(1);
    }

    @Test
    void concurrentDuplicatesCreateExactlyOnePayment() throws Exception {
        String key = PaymentTestSupport.key();
        String body = PaymentTestSupport.paymentBody(4_999, "automatic", "tok_f");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Callable<ResponseEntity<String>>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) calls.add(() -> post("/v1/payments", key, body));
        List<ResponseEntity<String>> responses = new ArrayList<>();
        for (Future<ResponseEntity<String>> f : pool.invokeAll(calls)) responses.add(f.get());
        pool.shutdown();

        assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode().value()).isIn(201, 409));
        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 201)
                .map(r -> readId(r.getBody())).distinct()).hasSize(1);
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM payments WHERE merchant_id = ?", merchant)).isEqualTo(1);
    }

    @Test
    void lostAcquirerResponseIsRecoveredFromTheWriteAheadRecord() throws Exception {
        // Amount ending in 61: the simulator approves, then "times out" before answering.
        JsonNode p = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(1_061, "automatic", "tok_g")).getBody());
        assertThat(p.get("status").asText()).isEqualTo("authorizing");

        Thread.sleep(5);
        int resolved = operations.recoverStaleAuthorizations(Duration.ZERO, 50);

        assertThat(resolved).isGreaterThanOrEqualTo(1);
        JsonNode after = json.readTree(get("/v1/payments/" + p.get("id").asText(), merchant).getBody());
        assertThat(after.get("status").asText()).isEqualTo("captured");
    }

    @Test
    void acquirerDeclineIsRecordedWithItsCode() throws Exception {
        JsonNode p = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(2_051, "automatic", "tok_h")).getBody());
        assertThat(p.get("status").asText()).isEqualTo("declined");
        assertThat(p.get("decline_code").asText()).isEqualTo("insufficient_funds");
    }

    @Test
    void manualCaptureThenRefundsWithinTheCapturedAmount() throws Exception {
        JsonNode p = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(10_000, "manual", "tok_i")).getBody());
        assertThat(p.get("status").asText()).isEqualTo("authorized");
        String id = p.get("id").asText();

        JsonNode captured = json.readTree(post("/v1/payments/" + id + "/capture", PaymentTestSupport.key(), "{\"amount_to_capture\":8000}").getBody());
        assertThat(captured.get("status").asText()).isEqualTo("captured");
        assertThat(captured.get("amount_captured").asLong()).isEqualTo(8_000);

        ResponseEntity<String> refund = post("/v1/refunds", PaymentTestSupport.key(), "{\"payment_id\":\"" + id + "\",\"amount\":3000}");
        assertThat(refund.getStatusCode().value()).isEqualTo(201);
        JsonNode refundBody = json.readTree(refund.getBody());
        OpenApiContract.assertMatches(PUBLIC, "Refund", refundBody);
        assertThat(refundBody.get("status").asText()).isEqualTo("succeeded");

        ResponseEntity<String> tooMuch = post("/v1/refunds", PaymentTestSupport.key(), "{\"payment_id\":\"" + id + "\",\"amount\":5001}");
        assertThat(tooMuch.getStatusCode().value()).isEqualTo(422);
        assertThat(json.readTree(tooMuch.getBody()).get("code").asText()).isEqualTo("amount_exceeds_refundable");

        post("/v1/refunds", PaymentTestSupport.key(), "{\"payment_id\":\"" + id + "\"}");      // the rest
        JsonNode after = json.readTree(get("/v1/payments/" + id, merchant).getBody());
        assertThat(after.get("status").asText()).isEqualTo("refunded");
        assertThat(after.get("amount_refunded").asLong()).isEqualTo(8_000);
    }

    @Test
    void cancelVoidsAnAuthorizationButNotACapture() throws Exception {
        String manual = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(7_000, "manual", "tok_j")).getBody()).get("id").asText();
        JsonNode canceled = json.readTree(post("/v1/payments/" + manual + "/cancel", PaymentTestSupport.key(), "{\"reason\":\"abandoned\"}").getBody());
        assertThat(canceled.get("status").asText()).isEqualTo("canceled");

        String auto = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(7_000, "automatic", "tok_k")).getBody()).get("id").asText();
        ResponseEntity<String> refused = post("/v1/payments/" + auto + "/cancel", PaymentTestSupport.key(), "{}");
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(json.readTree(refused.getBody()).get("code").asText()).isEqualTo("payment_not_cancelable");
    }

    @Test
    void merchantsCannotSeeEachOthersPayments() throws Exception {
        String id = json.readTree(post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(4_999, "automatic", "tok_l")).getBody()).get("id").asText();
        UUID other = PaymentTestSupport.newMerchant(false);
        assertThat(get("/v1/payments/" + id, other).getStatusCode().value()).isEqualTo(404);
        assertThat(get("/v1/payments/" + id, merchant).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void forgedOrMismatchedCardMetadataIsRejected() throws Exception {
        // Genuine vault signature, but issued for a different token (replayed metadata).
        String otherToken = PaymentTestSupport.paymentBody(4_999, "automatic", "tok_m", PaymentTestSupport.cardMetadata("tok_other", "fp_x"));
        ResponseEntity<String> mismatch = post("/v1/payments", PaymentTestSupport.key(), otherToken);
        assertThat(mismatch.getStatusCode().value()).isEqualTo(422);
        assertThat(json.readTree(mismatch.getBody()).get("code").asText()).isEqualTo("card_metadata_invalid");

        // Right token, but signed by someone other than the vault (forged fingerprint).
        String forged = TestKeys.sign(TestKeys.GATEWAY, new com.nimbusds.jwt.JWTClaimsSet.Builder().claim("token", "tok_n")
                .claim("brand", "visa").claim("bin", "424242").claim("last4", "4242").claim("fingerprint", "fresh_every_time")
                .expirationTime(new java.util.Date(System.currentTimeMillis() + 60_000)).build());
        ResponseEntity<String> selfSigned = post("/v1/payments", PaymentTestSupport.key(), PaymentTestSupport.paymentBody(4_999, "automatic", "tok_n", forged));
        assertThat(selfSigned.getStatusCode().value()).isEqualTo(422);
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM payments WHERE merchant_id = ?", merchant)).isZero();
    }

    @Test
    void cardNumbersInFreeTextAreRefusedAndMissingScopeIsForbidden() throws Exception {
        String withPan = PaymentTestSupport.paymentBody(4_999, "automatic", "tok_o").replace("\"order_id\":\"ord_1\"", "\"note\":\"4111 1111 1111 1111\"");
        ResponseEntity<String> r = post("/v1/payments", PaymentTestSupport.key(), withPan);
        assertThat(r.getStatusCode().value()).isEqualTo(422);
        assertThat(json.readTree(r.getBody()).get("code").asText()).isEqualTo("card_number_detected");

        HttpHeaders h = headers(TestKeys.merchantToken(merchant, List.of("read")), PaymentTestSupport.key());
        ResponseEntity<String> noScope = http.postForEntity("/v1/payments", new HttpEntity<>(PaymentTestSupport.paymentBody(1, "automatic", "tok_p"), h), String.class);
        assertThat(noScope.getStatusCode().value()).isEqualTo(403);
    }

    private ResponseEntity<String> post(String path, String key, String body) {
        HttpHeaders h = headers(TestKeys.merchantToken(merchant, List.of("payments:write", "refunds:write", "read")), key);
        return http.postForEntity(path, new HttpEntity<>(body, h), String.class);
    }

    private ResponseEntity<String> get(String path, UUID asMerchant) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(TestKeys.merchantToken(asMerchant, List.of("read")));
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    private static HttpHeaders headers(String token, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        h.set("Idempotency-Key", key);
        return h;
    }

    private String readId(String body) {
        try {
            return json.readTree(body).get("id").asText();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
