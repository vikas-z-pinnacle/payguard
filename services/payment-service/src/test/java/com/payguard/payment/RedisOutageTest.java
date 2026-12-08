package com.payguard.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.test.TestKeys;
import java.util.List;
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
 * redis-core down: payments still work and a retry is still recognised, because PostgreSQL's
 * idempotency_keys table is the guarantee and Redis only the fast path (ADR-0008, ADR-0009).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.data.redis.host=127.0.0.1", "spring.data.redis.port=1"})
class RedisOutageTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PaymentTestSupport.properties(r, false);
    }

    @Autowired TestRestTemplate http;

    @Test
    void idempotencyFallsBackToTheDatabase() throws Exception {
        PaymentTestSupport.stubFraud(PaymentTestSupport.APPROVE_RESPONSE, 0);
        UUID merchant = PaymentTestSupport.newMerchant(false);
        String key = PaymentTestSupport.key();
        String body = PaymentTestSupport.paymentBody(4_999, "automatic", "tok_redis");

        ResponseEntity<String> first = post(merchant, key, body);
        ResponseEntity<String> retry = post(merchant, key, body);

        ObjectMapper json = new ObjectMapper();
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(json.readTree(first.getBody()).get("status").asText()).isEqualTo("captured");
        assertThat(json.readTree(retry.getBody()).get("id").asText()).isEqualTo(json.readTree(first.getBody()).get("id").asText());
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(PaymentTestSupport.count("SELECT count(*) FROM payments WHERE merchant_id = ?", merchant)).isEqualTo(1);
    }

    private ResponseEntity<String> post(UUID merchant, String key, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(TestKeys.merchantToken(merchant, List.of("payments:write")));
        h.set("Idempotency-Key", key);
        return http.postForEntity("/v1/payments", new HttpEntity<>(body, h), String.class);
    }
}
