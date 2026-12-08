package com.payguard.analytics.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.test.ClickHouseTestServer;
import com.payguard.test.Containers;
import com.payguard.test.TestKeys;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Container wiring and ClickHouse seeding (rows as analytics-ingestor writes them; MVs fill the rollups). */
final class ApiTestSupport {

    static final String REGISTRY = "mock://analytics-api-tests";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final AtomicLong VERSION = new AtomicLong();

    private ApiTestSupport() {}

    static void properties(DynamicPropertyRegistry r) {
        r.add("payguard.clickhouse.url", ClickHouseTestServer::url);
        r.add("spring.data.redis.host", () -> Containers.redis().getHost());
        r.add("spring.data.redis.port", () -> Containers.redis().getMappedPort(6379));
        r.add("payguard.internal-auth.public-key-pem", () -> TestKeys.publicKeyPem(TestKeys.GATEWAY));
        r.add("payguard.live.bootstrap-servers", () -> Containers.kafka().getBootstrapServers());
        r.add("payguard.live.schema-registry-url", () -> REGISTRY);
    }

    static String merchantUser(UUID merchant) {
        return TestKeys.dashboardToken("user-" + merchant, merchant, List.of("MERCHANT_ANALYST"));
    }

    static String opsUser() {
        return TestKeys.dashboardToken("ops-analyst-1", TestKeys.PLATFORM, List.of("OPS_ANALYST"));
    }

    /** A payment as seeded; each event call appends one payment_events row. */
    static final class Payment {
        final UUID merchant;
        final UUID id = UUID.randomUUID();
        final Instant createdAt;
        final long amount;
        String country = "IN", brand = "visa", device = "mobile", currency = "INR";
        int score;
        private final List<String> rows = new ArrayList<>();
        private long captured, refunded;

        Payment(UUID merchant, Instant createdAt, long amount, int score) {
            this.merchant = merchant;
            this.createdAt = createdAt;
            this.amount = amount;
            this.score = score;
        }

        Payment where(String country, String brand, String device) {
            this.country = country;
            this.brand = brand;
            this.device = device;
            return this;
        }

        Payment authorized() { return event("PaymentAuthorized", createdAt, "AUTHORIZED", 0, "APPROVE", "", ""); }

        Payment captured(Instant at) {
            captured = amount;
            return event("PaymentCaptured", at, "CAPTURED", amount, "APPROVE", "", "");
        }

        Payment refunded(Instant at, long refund) {
            refunded += refund;
            return event("RefundSucceeded", at, refunded < amount ? "PARTIALLY_REFUNDED" : "REFUNDED", refund, "APPROVE", "", "");
        }

        Payment declinedByFraud() { return event("PaymentDeclined", createdAt, "DECLINED", 0, "DECLINE", "FRAUD", "fraud_declined"); }

        Payment declinedByAcquirer(String code) { return event("PaymentDeclined", createdAt, "DECLINED", 0, "APPROVE", "ACQUIRER", code); }

        private Payment event(String type, Instant at, String status, long moved, String decision, String source, String code) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("event_id", UUID.randomUUID().toString());
            r.put("event_type", type);
            r.put("occurred_at", DT.format(at));
            r.put("merchant_id", merchant.toString());
            r.put("payment_id", id.toString());
            r.put("aggregate_version", VERSION.incrementAndGet());
            r.put("status", status);
            r.put("capture_method", "AUTOMATIC");
            r.put("currency", currency);
            r.put("amount_minor", amount);
            r.put("amount_captured_minor", captured);
            r.put("amount_refunded_minor", refunded);
            r.put("event_amount_minor", moved);
            r.put("card_brand", brand);
            r.put("card_country", "IN");
            r.put("card_funding", "credit");
            r.put("card_bin", "424242");
            r.put("card_fingerprint", "fp_" + id);
            r.put("customer_email_hash", "eh_" + id);
            r.put("ip_country", country);
            r.put("device_type", device);
            r.put("billing_country", "IN");
            r.put("fraud_decision", decision);
            r.put("fraud_score", score);
            r.put("fraud_reasons", "DECLINE".equals(decision) ? List.of("velocity_cards_per_ip_10m") : List.of());
            r.put("fraud_degraded", false);
            r.put("fraud_unscored", false);
            r.put("decline_source", source);
            r.put("decline_code", code);
            r.put("created_at", DT.format(createdAt));
            rows.add(json(r));
            return this;
        }
    }

    static void insertPayments(Payment... payments) {
        StringBuilder body = new StringBuilder("INSERT INTO payguard.payment_events FORMAT JSONEachRow\n");
        for (Payment p : payments) p.rows.forEach(row -> body.append(row).append('\n'));
        ClickHouseTestServer.query(body.toString());
    }

    static void insertFraudDecision(UUID merchant, UUID payment, String decision, int score, Instant at, long amount) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("decided_at", DT.format(at));
        r.put("merchant_id", merchant.toString());
        r.put("payment_id", payment.toString());
        r.put("event_id", UUID.randomUUID().toString());
        r.put("decision", decision);
        r.put("score", score);
        r.put("reasons", score >= 50 ? List.of("high_amount_new_card") : List.of());
        r.put("degraded", false);
        r.put("model_version", "logistic-reference-1");
        r.put("latency_micros", 850);
        r.put("amount_minor", amount);
        r.put("currency", "INR");
        r.put("card_fingerprint", "fp_" + payment);
        ClickHouseTestServer.query("INSERT INTO payguard.fraud_decisions FORMAT JSONEachRow\n" + json(r));
    }

    private static String json(Map<String, Object> row) {
        try {
            return JSON.writeValueAsString(row);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
