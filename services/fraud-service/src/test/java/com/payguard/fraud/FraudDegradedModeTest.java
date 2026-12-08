package com.payguard.fraud;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * redis-fraud unreachable: scoring must still answer, fast, flagged degraded, using the rules
 * that don't need velocity (ADR-0008). A 500 here would trigger the merchant fallback policy
 * for every payment instead of just losing velocity signal.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payguard.fraud.publish-decisions=false",
        "spring.data.redis.host=127.0.0.1",
        "spring.data.redis.port=1",              // nothing listens here
        "payguard.fraud.velocity-deadline=40ms"})
class FraudDegradedModeTest {

    @Autowired
    TestRestTemplate http;

    @Test
    void scoresWithoutRedisWithinBudget() throws Exception {
        String body = """
                {"payment_id":"%s","merchant_id":"0193a1b2-0000-7000-8000-0000000000aa","amount":150000,"currency":"INR",
                 "card":{"fingerprint":"fp_x","bin":"424242","brand":"visa","country":"IN","funding":"prepaid"},
                 "ip_hash":"ip_x","ip_country":"US","merchant_policy":{"review_score":60,"decline_score":85}}"""
                .formatted(UUID.randomUUID());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        http.postForEntity("/internal/v1/scores", new HttpEntity<>(body, headers), String.class);   // warm-up
        long start = System.nanoTime();
        ResponseEntity<String> response = http.postForEntity("/internal/v1/scores", new HttpEntity<>(body, headers), String.class);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode r = new ObjectMapper().readTree(response.getBody());
        assertThat(r.get("degraded").asBoolean()).isTrue();
        assertThat(r.get("reasons").findValuesAsText("code")).contains("country_mismatch", "prepaid_high_amount");
        assertThat(elapsedMs).as("degraded scoring stays inside the 100 ms budget").isLessThan(100);
    }
}
