package com.payguard.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.payguard.payment.PaymentTestSupport.LEDGER;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.common.db.ApiIds;
import com.payguard.common.db.UuidV7;
import com.payguard.events.common.EventEnvelope;
import com.payguard.events.ledger.LedgerPostingRejected;
import com.payguard.payment.adapter.in.kafka.PaymentKafkaListeners;
import com.payguard.payment.application.PaymentOperations;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Payouts against a ledger stand-in, and the ledger-rejection compensation path of the saga. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PayoutsAndCompensationTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PaymentTestSupport.properties(r, true);
    }

    @Autowired TestRestTemplate http;
    @Autowired PaymentOperations operations;
    private final ObjectMapper json = new ObjectMapper();
    private UUID merchant;

    @BeforeEach
    void setUp() throws Exception {
        PaymentTestSupport.stubFraud(PaymentTestSupport.APPROVE_RESPONSE, 0);
        LEDGER.resetAll();
        PaymentTestSupport.stubVerifiedBankAccounts();
        merchant = PaymentTestSupport.newMerchant(true);
    }

    @Test
    void payoutReservesFundsInTheLedgerAndIsIdempotent() throws Exception {
        LEDGER.stubFor(post(urlEqualTo("/internal/v1/reservations")).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{}")));
        String key = PaymentTestSupport.key();
        String body = "{\"amount\":5000,\"currency\":\"INR\",\"bank_account_id\":\"" + ApiIds.encode(ApiIds.BANK_ACCOUNT, UUID.randomUUID()) + "\"}";

        ResponseEntity<String> created = postAs(merchant, "/v1/payouts", key, body);
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        JsonNode payout = json.readTree(created.getBody());
        OpenApiContract.assertMatches("public/payguard-v1.yaml", "Payout", payout);
        assertThat(payout.get("status").asText()).isEqualTo("pending");

        ResponseEntity<String> retry = postAs(merchant, "/v1/payouts", key, body);
        assertThat(json.readTree(retry.getBody()).get("id").asText()).isEqualTo(payout.get("id").asText());

        UUID payoutId = ApiIds.decode(ApiIds.PAYOUT, payout.get("id").asText()).orElseThrow();
        LEDGER.verify(postRequestedFor(urlEqualTo("/internal/v1/reservations")).withRequestBody(equalToJson(
                "{\"payout_id\":\"" + payoutId + "\",\"merchant_id\":\"" + merchant + "\",\"amount\":5000,\"currency\":\"INR\"}")));
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM outbox WHERE event_type = 'PayoutRequested' AND aggregate_id = ?", merchant)).isEqualTo(1);

        LEDGER.stubFor(post(urlMatching("/internal/v1/reservations/.*/release")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{}")));
        JsonNode canceled = json.readTree(postAs(merchant, "/v1/payouts/" + payout.get("id").asText() + "/cancel", PaymentTestSupport.key(), "").getBody());
        assertThat(canceled.get("status").asText()).isEqualTo("canceled");
        LEDGER.verify(postRequestedFor(urlEqualTo("/internal/v1/reservations/" + payoutId + "/release")));
    }

    @Test
    void insufficientBalanceCreatesNoPayout() throws Exception {
        LEDGER.stubFor(post(urlEqualTo("/internal/v1/reservations")).willReturn(aResponse().withStatus(422)
                .withHeader("Content-Type", "application/problem+json")
                .withBody("{\"type\":\"https://docs.payguard.example/errors/insufficient_balance\",\"title\":\"x\",\"status\":422,\"code\":\"insufficient_balance\"}")));
        ResponseEntity<String> r = postAs(merchant, "/v1/payouts", PaymentTestSupport.key(),
                "{\"amount\":999999,\"currency\":\"INR\",\"bank_account_id\":\"" + ApiIds.encode(ApiIds.BANK_ACCOUNT, UUID.randomUUID()) + "\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(422);
        assertThat(json.readTree(r.getBody()).get("code").asText()).isEqualTo("insufficient_balance");
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM payouts WHERE merchant_id = ?", merchant)).isZero();
    }

    @Test
    void merchantServiceStubHonoursTheProviderContract() throws Exception {
        String sample = PaymentTestSupport.VERIFIED_ACCOUNT_TEMPLATE.replace("{{request.pathSegments.[5]}}", UUID.randomUUID().toString())
                .replace("{{request.pathSegments.[3]}}", UUID.randomUUID().toString());
        OpenApiContract.assertResponse("internal/merchant-internal-v1.yaml",
                "/internal/v1/merchants/{merchant_id}/bank-accounts/{bank_account_id}", "get", 200, json.readTree(sample));
    }

    @Test
    void unverifiedBankAccountIsRejectedBeforeAnyReservation() throws Exception {
        PaymentTestSupport.MERCHANT.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching("/internal/v1/merchants/.*")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(PaymentTestSupport.VERIFIED_ACCOUNT_TEMPLATE
                        .replace("VERIFIED", "PENDING_VERIFICATION"))));
        ResponseEntity<String> r = postAs(merchant, "/v1/payouts", PaymentTestSupport.key(),
                "{\"amount\":5000,\"currency\":\"INR\",\"bank_account_id\":\"" + ApiIds.encode(ApiIds.BANK_ACCOUNT, UUID.randomUUID()) + "\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(422);
        assertThat(json.readTree(r.getBody()).get("code").asText()).isEqualTo("bank_account_invalid");
        assertThat(LEDGER.getAllServeEvents()).isEmpty();
    }

    @Test
    void merchantServiceOutageIsARetryable503AndNothingIsReserved() throws Exception {
        PaymentTestSupport.MERCHANT.resetAll();
        PaymentTestSupport.MERCHANT.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching("/internal/v1/merchants/.*"))
                .willReturn(aResponse().withStatus(503)));
        String key = PaymentTestSupport.key();
        String body = "{\"amount\":5000,\"currency\":\"INR\",\"bank_account_id\":\"" + ApiIds.encode(ApiIds.BANK_ACCOUNT, UUID.randomUUID()) + "\"}";
        ResponseEntity<String> r = postAs(merchant, "/v1/payouts", key, body);
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(json.readTree(r.getBody()).get("retryable").asBoolean()).isTrue();
        assertThat(PaymentTestSupport.MERCHANT.getAllServeEvents()).hasSize(3); // 1 try + 2 jittered retries
        assertThat(LEDGER.getAllServeEvents()).isEmpty();

        // Once merchant-service is back, the same Idempotency-Key succeeds.
        PaymentTestSupport.stubVerifiedBankAccounts();
        LEDGER.stubFor(post(urlEqualTo("/internal/v1/reservations")).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{}")));
        assertThat(postAs(merchant, "/v1/payouts", key, body).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void ledgerRejectionReversesTheCapturedPaymentOnce() throws Exception {
        JsonNode p = json.readTree(postAs(merchant, "/v1/payments", PaymentTestSupport.key(),
                PaymentTestSupport.paymentBody(12_000, "automatic", "tok_r")).getBody());
        UUID paymentId = ApiIds.decode(ApiIds.PAYMENT, p.get("id").asText()).orElseThrow();

        LedgerPostingRejected event = LedgerPostingRejected.newBuilder()
                .setEnvelope(EventEnvelope.newBuilder().setEventId(UuidV7.generate(Clock.systemUTC())).setEventType("LedgerPostingRejected")
                        .setOccurredAt(Instant.now()).setMerchantId(merchant).setAggregateId(paymentId).setAggregateVersion(1)
                        .setProducer("ledger-service").build())
                .setSourceType("payment").setSourceId(paymentId).setPostingType("capture").setReasonCode("merchant_frozen").build();
        var rejection = PaymentKafkaListeners.toRejection(event);
        assertThat(rejection).isNotNull();

        operations.compensateLedgerRejection(rejection.paymentId(), rejection.reasonCode());
        operations.compensateLedgerRejection(rejection.paymentId(), rejection.reasonCode());   // redelivery: no-op

        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(TestKeys.merchantToken(merchant, List.of("read")));
        JsonNode after = json.readTree(http.exchange("/v1/payments/" + p.get("id").asText(), org.springframework.http.HttpMethod.GET,
                new HttpEntity<>(h), String.class).getBody());
        assertThat(after.get("status").asText()).isEqualTo("reversed");
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM outbox WHERE aggregate_id = ? AND event_type = 'PaymentReversed'", paymentId)).isEqualTo(1);
    }

    private ResponseEntity<String> postAs(UUID asMerchant, String path, String key, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(TestKeys.merchantToken(asMerchant, List.of("payments:write", "payouts:write", "read")));
        h.set("Idempotency-Key", key);
        return http.postForEntity(path, new HttpEntity<>(body, h), String.class);
    }
}
