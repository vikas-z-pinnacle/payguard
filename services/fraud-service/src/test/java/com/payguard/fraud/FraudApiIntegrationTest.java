package com.payguard.fraud;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.test.Containers;
import com.payguard.test.OpenApiContract;
import java.util.UUID;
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

/**
 * Real Redis, real HTTP. Every request and response is checked against
 * contracts/openapi/internal/fraud-internal-v1.yaml (provider side of the contract).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "payguard.fraud.publish-decisions=false")
class FraudApiIntegrationTest {

    private static final String SPEC = "internal/fraud-internal-v1.yaml";

    @DynamicPropertySource
    static void redis(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", () -> Containers.redis().getHost());
        r.add("spring.data.redis.port", () -> Containers.redis().getMappedPort(6379));
        r.add("payguard.fraud.velocity-deadline", () -> "500ms");   // CI machines are slower than prod
    }

    @Autowired
    TestRestTemplate http;
    private final ObjectMapper json = new ObjectMapper();

    private String request(String fingerprint, String ipHash, long amount) {
        return """
                {"payment_id":"%s","merchant_id":"0193a1b2-0000-7000-8000-0000000000aa","amount":%d,"currency":"INR",
                 "card":{"fingerprint":"%s","bin":"424242","brand":"visa","country":"IN","funding":"credit"},
                 "customer_email_hash":"e_%s","ip_hash":"%s","ip_country":"IN","device_id_hash":"d_%s","device_type":"mobile",
                 "billing_country":"IN","merchant_policy":{"review_score":60,"decline_score":85}}"""
                .formatted(UUID.randomUUID(), amount, fingerprint, fingerprint, ipHash, ipHash);
    }

    private JsonNode score(String body) throws Exception {
        OpenApiContract.assertMatches(SPEC, "ScoreRequest", json.readTree(body));
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = http.postForEntity("/internal/v1/scores", new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode node = json.readTree(response.getBody());
        OpenApiContract.assertMatches(SPEC, "ScoreResponse", node);
        return node;
    }

    @Test
    void firstPaymentFromAFreshCardAndIpIsApproved() throws Exception {
        JsonNode r = score(request("fp_" + UUID.randomUUID(), "ip_" + UUID.randomUUID(), 4_999));
        assertThat(r.get("decision").asText()).isEqualTo("APPROVE");
        assertThat(r.get("degraded").asBoolean()).isFalse();
        assertThat(r.get("model_version").asText()).isEqualTo("logistic-reference-1");
    }

    @Test
    void cardTestingAttackIsCaughtByVelocityFeatures() throws Exception {
        String attackerIp = "ip_" + UUID.randomUUID();
        JsonNode last = null;
        for (int i = 0; i < 6; i++) {                     // six different cards from one IP
            last = score(request("fp_" + UUID.randomUUID(), attackerIp, 100));
        }
        assertThat(last.get("decision").asText()).isIn("REVIEW", "DECLINE");
        assertThat(last.get("reasons").findValuesAsText("code")).contains("velocity_cards_per_ip_10m");
        assertThat(last.get("score").asInt()).isGreaterThanOrEqualTo(60);
    }

    @Test
    void warmUpRequestsLeaveNoVelocityTrace() throws Exception {
        String ip = "ip_" + UUID.randomUUID();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-PayGuard-Warmup", "true");
        for (int i = 0; i < 6; i++) {                     // would be a card-testing pattern if it were recorded
            ResponseEntity<String> r = http.postForEntity("/internal/v1/scores",
                    new HttpEntity<>(request("fp_" + UUID.randomUUID(), ip, 100), headers), String.class);
            assertThat(r.getStatusCode().value()).isEqualTo(200);
            JsonNode node = json.readTree(r.getBody());
            OpenApiContract.assertMatches(SPEC, "ScoreResponse", node);
            assertThat(node.get("degraded").asBoolean()).isTrue();
        }

        JsonNode real = score(request("fp_" + UUID.randomUUID(), ip, 100));
        assertThat(real.get("reasons").findValuesAsText("code")).doesNotContain("velocity_cards_per_ip_10m");
        assertThat(real.get("decision").asText()).isEqualTo("APPROVE");
    }

    @Test
    void invalidRequestIsRejectedWithProblemDetails() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = http.postForEntity("/internal/v1/scores",
                new HttpEntity<>("{\"amount\": -1}", headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getHeaders().getContentType()).hasToString("application/problem+json");
        assertThat(response.getBody()).contains("\"code\":\"validation_failed\"");
    }
}
