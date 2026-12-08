package com.payguard.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.payguard.test.Containers;
import com.payguard.test.TestKeys;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Shared fixtures: containers, WireMock stand-ins for fraud-service and ledger-service, tokens, owner-level DB reads. */
final class PaymentTestSupport {

    static final WireMockServer FRAUD = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    static final WireMockServer LEDGER = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    /** merchant-service stand-in; response templating echoes the ids from the path. */
    static final WireMockServer MERCHANT = new WireMockServer(WireMockConfiguration.options().dynamicPort().globalTemplating(true));

    static {
        FRAUD.start();
        LEDGER.start();
        MERCHANT.start();
        stubVerifiedBankAccounts();
    }

    /** Any bank account id is a verified INR account (contract: merchant-internal-v1.yaml, validated in PayoutsAndCompensationTest). */
    static void stubVerifiedBankAccounts() {
        MERCHANT.resetAll();
        MERCHANT.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching(
                "/internal/v1/merchants/[^/]+/bank-accounts/[^/]+")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody(VERIFIED_ACCOUNT_TEMPLATE)));
    }

    static final String VERIFIED_ACCOUNT_TEMPLATE = """
            {"bank_account_id":"{{request.pathSegments.[5]}}","merchant_id":"{{request.pathSegments.[3]}}","currency":"INR","last4":"9012","status":"VERIFIED"}""";

    static final String APPROVE_RESPONSE = """
            {"decision":"APPROVE","score":12,"reasons":[],"degraded":false,"model_version":"logistic-reference-1","latency_micros":850}""";

    private PaymentTestSupport() {}

    static void properties(DynamicPropertyRegistry r, boolean realRedis) {
        r.add("spring.datasource.url", () -> Containers.jdbcUrl("payments"));
        if (realRedis) {
            r.add("spring.data.redis.host", () -> Containers.redis().getHost());
            r.add("spring.data.redis.port", () -> Containers.redis().getMappedPort(6379));
        }
        r.add("payguard.payment.fraud.base-url", FRAUD::baseUrl);
        r.add("payguard.payment.ledger.base-url", LEDGER::baseUrl);
        r.add("payguard.payment.merchant.base-url", MERCHANT::baseUrl);
        r.add("payguard.payment.vault.public-key-pem", () -> TestKeys.publicKeyPem(TestKeys.VAULT));
        r.add("payguard.internal-auth.public-key-pem", () -> TestKeys.publicKeyPem(TestKeys.GATEWAY));
        r.add("payguard.schema-registry.url", () -> "mock://payment-tests");
        r.add("payguard.schema-registry.auto-register", () -> "true");
        r.add("payguard.payment.acquirer.simulated-latency", () -> "0ms");
        r.add("payguard.payment.recovery.enabled", () -> "false");
        r.add("spring.kafka.listener.auto-startup", () -> "false");
    }

    static void stubFraud(String responseJson, int delayMs) {
        FRAUD.resetAll();
        FRAUD.stubFor(post(urlEqualTo("/internal/v1/scores")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(responseJson).withFixedDelay(delayMs)));
    }

    /** Merchant config as merchant-service would project it (written as the table owner). */
    static UUID newMerchant(boolean payoutsEnabled) throws Exception {
        UUID merchant = UUID.randomUUID();
        try (Connection c = owner();
             PreparedStatement ps = c.prepareStatement("""
                     INSERT INTO merchant_config (merchant_id, status, default_currency, fraud_fallback_mode, fraud_fallback_threshold,
                         fraud_review_score, fraud_decline_score, payouts_enabled, version, updated_at)
                     VALUES (?, 'ACTIVE', 'INR', 'THRESHOLD', 20000, 60, 85, ?, 1, now())""")) {
            ps.setObject(1, merchant);
            ps.setBoolean(2, payoutsEnabled);
            ps.executeUpdate();
        }
        return merchant;
    }

    static String cardMetadata(String token, String fingerprint) {
        return TestKeys.cardMetadata(token, Map.of("brand", "visa", "bin", "424242", "last4", "4242", "exp_month", 12,
                "exp_year", 2030, "country", "IN", "funding", "credit", "fingerprint", fingerprint));
    }

    static String paymentBody(long amount, String captureMethod, String token) {
        return paymentBody(amount, captureMethod, token, cardMetadata(token, "fp_" + token));
    }

    /** Explicit metadata (ECDSA signatures are randomised, so a body can't be edited by string replace). */
    static String paymentBody(long amount, String captureMethod, String token, String tokenMetadata) {
        return """
                {"amount":%d,"currency":"INR","capture_method":"%s",
                 "payment_method":{"type":"card","token":"%s","token_metadata":"%s"},
                 "customer":{"email":"Asha@Example.com"},"device":{"ip_address":"203.0.113.7","device_id":"dev-1",
                 "user_agent":"Mozilla/5.0 (iPhone)"},"billing_address":{"country":"IN"},"metadata":{"order_id":"ord_1"}}"""
                .formatted(amount, captureMethod, token, tokenMetadata);
    }

    static int count(String sql, Object... args) throws Exception {
        try (Connection c = owner(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    static Connection owner() throws Exception {
        return DriverManager.getConnection(Containers.jdbcUrl("payments"), "payment_owner", "payment_owner");
    }

    static String key() {
        return "test-" + UUID.randomUUID() + "-" + Instant.now().toEpochMilli();
    }
}
