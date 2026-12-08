package com.payguard.merchant;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.events.merchants.MerchantState;
import com.payguard.events.merchants.MerchantStatus;
import com.payguard.events.merchants.WebhookEndpointState;
import com.payguard.test.Containers;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

/** merchant-service against real PostgreSQL (row-level security, app role != owner) with its outbox. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MerchantApiIntegrationTest {

    private static final String DASHBOARD = "dashboard/dashboard-v1.yaml";
    private static final String INTERNAL = "internal/merchant-internal-v1.yaml";
    private static final String REGISTRY = "mock://merchant-tests";
    private static final String OPS_ADMIN = TestKeys.dashboardToken("ops-admin-1", TestKeys.PLATFORM, List.of("PLATFORM_ADMIN"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        byte[] kek = new byte[32];
        new SecureRandom().nextBytes(kek);
        r.add("spring.datasource.url", () -> Containers.jdbcUrl("merchants"));
        r.add("payguard.internal-auth.public-key-pem", () -> TestKeys.publicKeyPem(TestKeys.GATEWAY));
        r.add("payguard.schema-registry.url", () -> REGISTRY);
        r.add("payguard.schema-registry.auto-register", () -> "true");
        r.add("payguard.merchant.keyring.keks.local-1", () -> Base64.getEncoder().encodeToString(kek));
    }

    @Autowired
    TestRestTemplate http;

    private final ObjectMapper json = new ObjectMapper();

    // ---- onboarding and settings -------------------------------------------------------------

    @Test
    void opsOnboardsAMerchantWhoseAdminManagesSettingsWithOptimisticLocking() throws Exception {
        UUID merchant = onboard("admin-" + UUID.randomUUID());
        String admin = merchantToken(merchant, "MERCHANT_ADMIN");

        ResponseEntity<String> read = call(HttpMethod.GET, "/dashboard/v1/merchant/settings", admin, null, null);
        JsonNode settings = json.readTree(read.getBody());
        OpenApiContract.assertMatches(DASHBOARD, "MerchantSettings", settings);
        assertThat(settings.get("status").asText()).isEqualTo("active");
        assertThat(read.getHeaders().getETag()).isEqualTo("\"0\"");

        String patch = """
                {"display_name":"Acme Store","fraud_policy":{"fallback_mode":"decline_all","review_score":50}}""";
        JsonNode updated = body(call(HttpMethod.PATCH, "/dashboard/v1/merchant/settings", admin, patch, "0"), 200);
        assertThat(updated.get("display_name").asText()).isEqualTo("Acme Store");
        assertThat(updated.at("/fraud_policy/fallback_mode").asText()).isEqualTo("decline_all");
        assertThat(updated.at("/fraud_policy/decline_score").asInt()).isEqualTo(85); // untouched by the merge-patch
        assertThat(updated.get("version").asText()).isEqualTo("1");

        // A second writer that read version 0 loses: 412, nothing changes.
        assertThat(body(call(HttpMethod.PATCH, "/dashboard/v1/merchant/settings", admin, "{\"display_name\":\"Late\"}", "0"), 412)
                .get("code").asText()).isEqualTo("version_mismatch");
        assertThat(body(call(HttpMethod.PATCH, "/dashboard/v1/merchant/settings", admin, "{\"plan\":\"gold\"}", "1"), 400)
                .get("code").asText()).isEqualTo("unknown_field");
        assertThat(body(call(HttpMethod.PATCH, "/dashboard/v1/merchant/settings", admin,
                "{\"fraud_policy\":{\"review_score\":90}}", "1"), 400).get("code").asText()).isEqualTo("invalid_fraud_policy");

        // Analysts can read but not write.
        String analyst = merchantToken(merchant, "MERCHANT_ANALYST");
        body(call(HttpMethod.GET, "/dashboard/v1/merchant/settings", analyst, null, null), 200);
        body(call(HttpMethod.PATCH, "/dashboard/v1/merchant/settings", analyst, "{\"display_name\":\"x\"}", "1"), 403);

        // Every change published the full state (what payment, ledger and the gateway consume).
        MerchantState last = (MerchantState) lastEvent(merchant, "MerchantState");
        assertThat(last.getDisplayName()).isEqualTo("Acme Store");
        assertThat(last.getFraudPolicy().getFallbackMode().name()).isEqualTo("DECLINE_ALL");
        assertThat(last.getFraudPolicy().getReviewScore()).isEqualTo(50);
    }

    @Test
    void freezingIsAnOpsDecisionAndIsPublished() throws Exception {
        UUID merchant = onboard("admin-" + UUID.randomUUID());
        JsonNode frozen = body(call(HttpMethod.POST, "/dashboard/v1/admin/merchants/" + merchant + "/status", OPS_ADMIN,
                "{\"status\":\"frozen\",\"reason\":\"chargeback spike under review\"}", null), 200);
        assertThat(frozen.get("status").asText()).isEqualTo("frozen");
        assertThat(((MerchantState) lastEvent(merchant, "MerchantState")).getStatus()).isEqualTo(MerchantStatus.FROZEN);

        body(call(HttpMethod.POST, "/dashboard/v1/admin/merchants/" + merchant + "/status", merchantToken(merchant, "MERCHANT_ADMIN"),
                "{\"status\":\"active\",\"reason\":\"let me out\"}", null), 403);
        body(call(HttpMethod.POST, "/dashboard/v1/admin/merchants/" + merchant + "/status", OPS_ADMIN,
                "{\"status\":\"closed\",\"reason\":\"merchant offboarded\"}", null), 200);
        assertThat(body(call(HttpMethod.POST, "/dashboard/v1/admin/merchants/" + merchant + "/status", OPS_ADMIN,
                "{\"status\":\"active\",\"reason\":\"reopen please\"}", null), 409).get("code").asText()).isEqualTo("invalid_status_transition");
    }

    // ---- API keys ------------------------------------------------------------------------------

    @Test
    void apiKeySecretIsShownOnceStoredSealedAndServedOnlyToTheGateway() throws Exception {
        UUID merchant = onboard("admin-" + UUID.randomUUID());
        String admin = merchantToken(merchant, "MERCHANT_ADMIN");
        String developer = merchantToken(merchant, "MERCHANT_DEVELOPER");

        body(call(HttpMethod.POST, "/dashboard/v1/merchant/api-keys", developer, "{\"mode\":\"live\",\"scopes\":[\"read\"]}", null), 403);
        JsonNode created = body(call(HttpMethod.POST, "/dashboard/v1/merchant/api-keys", admin,
                "{\"mode\":\"live\",\"scopes\":[\"payments:write\",\"read\"],\"description\":\"checkout\"}", null), 201);
        String keyId = created.get("key_id").asText();
        String secret = created.get("secret").asText();
        assertThat(keyId).matches("^pk_live_[0-9A-Za-z]{24}$");

        // Listed without the secret; the database holds only ciphertext.
        JsonNode list = body(call(HttpMethod.GET, "/dashboard/v1/merchant/api-keys", developer, null, null), 200);
        list.forEach(k -> OpenApiContract.assertMatches(DASHBOARD, "ApiKey", k));
        assertThat(list.toString()).doesNotContain(secret);
        try (Connection c = owner(); PreparedStatement ps = c.prepareStatement("SELECT secret_ciphertext FROM api_keys WHERE id = ?")) {
            ps.setString(1, keyId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(new String(rs.getBytes(1), java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(secret.substring(3));
            }
        }

        // The gateway gets the plaintext, with no-store.
        ResponseEntity<String> creds = call(HttpMethod.GET, "/internal/v1/api-keys/" + keyId + "/credentials", null, null, null);
        assertThat(creds.getHeaders().getCacheControl()).contains("no-store");
        JsonNode c = json.readTree(creds.getBody());
        OpenApiContract.assertResponse(INTERNAL, "/internal/v1/api-keys/{key_id}/credentials", "get", 200, c);
        assertThat(c.get("secret").asText()).isEqualTo(secret);
        assertThat(c.get("merchant_status").asText()).isEqualTo("ACTIVE");

        // Revocation: status flips and MerchantState lists the key so gateways drop it immediately.
        assertThat(body(call(HttpMethod.POST, "/dashboard/v1/merchant/api-keys/" + keyId + "/revoke", admin, "", null), 200)
                .get("status").asText()).isEqualTo("revoked");
        assertThat(json.readTree(call(HttpMethod.GET, "/internal/v1/api-keys/" + keyId + "/credentials", null, null, null).getBody())
                .get("status").asText()).isEqualTo("REVOKED");
        assertThat(((MerchantState) lastEvent(merchant, "MerchantState")).getRevokedApiKeyIds()).contains(keyId);
        body(call(HttpMethod.GET, "/internal/v1/api-keys/pk_live_000000000000000000000000/credentials", null, null, null), 404);
    }

    // ---- webhook endpoints ---------------------------------------------------------------------

    @Test
    void webhookEndpointsRejectInternalUrlsAndRotateWithAnOverlap() throws Exception {
        UUID merchant = onboard("admin-" + UUID.randomUUID());
        String dev = merchantToken(merchant, "MERCHANT_DEVELOPER");

        assertThat(body(call(HttpMethod.POST, "/dashboard/v1/merchant/webhook-endpoints", dev,
                "{\"url\":\"https://169.254.169.254/latest\",\"enabled_events\":[\"*\"]}", null), 400).get("code").asText())
                .isEqualTo("invalid_url");
        JsonNode created = body(call(HttpMethod.POST, "/dashboard/v1/merchant/webhook-endpoints", dev,
                "{\"url\":\"https://hooks.acme.example/payguard\",\"enabled_events\":[\"payment.captured\",\"refund.succeeded\"]}", null), 201);
        String endpointId = created.get("endpoint_id").asText();
        String firstSecret = created.get("signing_secret").asText();
        assertThat(firstSecret).startsWith("whsec_");
        OpenApiContract.assertMatches(DASHBOARD, "WebhookEndpoint", created);
        WebhookEndpointState state = (WebhookEndpointState) lastEvent(UUID.fromString(endpointId), "WebhookEndpointState");
        assertThat(state.getEnabledEvents()).containsExactly("payment.captured", "refund.succeeded");

        JsonNode rotated = body(call(HttpMethod.POST, "/dashboard/v1/merchant/webhook-endpoints/" + endpointId + "/rotate-secret", dev,
                "{\"overlap_hours\":24}", null), 200);
        String secondSecret = rotated.get("signing_secret").asText();
        JsonNode secrets = body(call(HttpMethod.GET, "/internal/v1/webhook-endpoints/" + endpointId + "/signing-secrets", null, null, null), 200);
        OpenApiContract.assertResponse(INTERNAL, "/internal/v1/webhook-endpoints/{endpoint_id}/signing-secrets", "get", 200, secrets);
        assertThat(secrets.get("current").asText()).isEqualTo(secondSecret);
        assertThat(secrets.get("previous").asText()).isEqualTo(firstSecret);
        assertThat(secrets.get("secret_version").asInt()).isEqualTo(2);

        JsonNode disabled = body(call(HttpMethod.PATCH, "/dashboard/v1/merchant/webhook-endpoints/" + endpointId, dev,
                "{\"status\":\"disabled\"}", null), 200);
        assertThat(disabled.get("status").asText()).isEqualTo("disabled");

        body(call(HttpMethod.DELETE, "/dashboard/v1/merchant/webhook-endpoints/" + endpointId, dev, null, null), 204);
        assertThat(lastEventIsTombstone(UUID.fromString(endpointId))).isTrue();
        body(call(HttpMethod.GET, "/internal/v1/webhook-endpoints/" + endpointId + "/signing-secrets", null, null, null), 404);
        assertThat(body(call(HttpMethod.GET, "/dashboard/v1/merchant/webhook-endpoints", dev, null, null), 200)).isEmpty();
    }

    // ---- bank accounts and isolation -----------------------------------------------------------

    @Test
    void bankAccountsAreMaskedAndUsableForPayoutsOnlyOnceVerified() throws Exception {
        UUID merchant = onboard("admin-" + UUID.randomUUID());
        String admin = merchantToken(merchant, "MERCHANT_ADMIN");
        JsonNode account = body(call(HttpMethod.POST, "/dashboard/v1/merchant/bank-accounts", admin, """
                {"country":"IN","currency":"INR","holder_name":"Acme Pvt Ltd","account_number":"123456789012","routing_code":"HDFC0001234"}""",
                null), 201);
        OpenApiContract.assertMatches(DASHBOARD, "BankAccount", account);
        assertThat(account.get("last4").asText()).isEqualTo("9012");
        assertThat(account.toString()).doesNotContain("123456789012");
        String id = account.get("bank_account_id").asText();

        JsonNode forPayout = body(call(HttpMethod.GET, "/internal/v1/merchants/" + merchant + "/bank-accounts/" + id, null, null, null), 200);
        OpenApiContract.assertResponse(INTERNAL, "/internal/v1/merchants/{merchant_id}/bank-accounts/{bank_account_id}", "get", 200, forPayout);
        assertThat(forPayout.get("status").asText()).isEqualTo("PENDING_VERIFICATION");

        body(call(HttpMethod.POST, "/dashboard/v1/admin/merchants/" + merchant + "/bank-accounts/" + id + "/verify", OPS_ADMIN, "", null), 200);
        assertThat(body(call(HttpMethod.GET, "/internal/v1/merchants/" + merchant + "/bank-accounts/" + id, null, null, null), 200)
                .get("status").asText()).isEqualTo("VERIFIED");
        // Another merchant's id in the path finds nothing (RLS + predicate).
        body(call(HttpMethod.GET, "/internal/v1/merchants/" + UUID.randomUUID() + "/bank-accounts/" + id, null, null, null), 404);
    }

    @Test
    void merchantsCannotSeeOrTouchEachOther() throws Exception {
        String subjectA = "admin-" + UUID.randomUUID();
        UUID a = onboard(subjectA);
        UUID b = onboard("admin-" + UUID.randomUUID());
        String adminA = merchantToken(a, "MERCHANT_ADMIN");
        String adminB = merchantToken(b, "MERCHANT_ADMIN");
        String keyA = body(call(HttpMethod.POST, "/dashboard/v1/merchant/api-keys", adminA, "{\"mode\":\"test\",\"scopes\":[\"read\"]}", null), 201)
                .get("key_id").asText();

        assertThat(body(call(HttpMethod.GET, "/dashboard/v1/merchant/api-keys?merchant_id=" + a, adminB, null, null), 403)
                .get("code").asText()).isEqualTo("tenant_mismatch");
        assertThat(body(call(HttpMethod.GET, "/dashboard/v1/merchant/api-keys", adminB, null, null), 200).toString()).doesNotContain(keyA);
        body(call(HttpMethod.POST, "/dashboard/v1/merchant/api-keys/" + keyA + "/revoke", adminB, "", null), 404);
        body(call(HttpMethod.GET, "/dashboard/v1/merchant/settings", null, null, null), 401);

        // Memberships drive the gateway's merchant selection.
        JsonNode memberships = body(call(HttpMethod.GET, "/internal/v1/members/" + subjectA + "/merchants", null, null, null), 200);
        OpenApiContract.assertResponse(INTERNAL, "/internal/v1/members/{subject}/merchants", "get", 200, memberships);
        assertThat(memberships).singleElement().satisfies(m -> {
            assertThat(m.get("merchant_id").asText()).isEqualTo(a.toString());
            assertThat(m.get("role").asText()).isEqualTo("MERCHANT_ADMIN");
        });

        // Defence in depth: as the application role, bound to B, the database itself hides A's keys.
        try (Connection c = DriverManager.getConnection(Containers.jdbcUrl("merchants"), "merchant_app", "merchant_app")) {
            c.setAutoCommit(false);
            try (PreparedStatement bind = c.prepareStatement("SELECT set_config('app.merchant_id', ?, true)")) {
                bind.setString(1, b.toString());
                bind.executeQuery();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM api_keys WHERE id = ?")) {
                ps.setString(1, keyA);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getInt(1)).isZero();
                }
            }
            c.rollback();
        }
    }

    // ---- helpers -------------------------------------------------------------------------------

    private UUID onboard(String adminSubject) throws Exception {
        JsonNode m = body(call(HttpMethod.POST, "/dashboard/v1/admin/merchants", OPS_ADMIN, """
                {"legal_name":"Acme Pvt Ltd","display_name":"Acme","country":"IN","default_currency":"INR","mcc":"5411",
                 "admin_subject":"%s"}""".formatted(adminSubject), null), 201);
        OpenApiContract.assertMatches(DASHBOARD, "MerchantSettings", m);
        return UUID.fromString(m.get("merchant_id").asText());
    }

    private static String merchantToken(UUID merchant, String role) {
        return TestKeys.dashboardToken("user-" + role + "-" + merchant, merchant, List.of(role));
    }

    private ResponseEntity<String> call(HttpMethod method, String path, String token, String body, String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        if (ifMatch != null) headers.setIfMatch("\"" + ifMatch + "\"");
        if (body != null) headers.setContentType(method == HttpMethod.PATCH ? MediaType.valueOf("application/merge-patch+json") : MediaType.APPLICATION_JSON);
        return http.exchange(path, method, new HttpEntity<>(body == null || body.isEmpty() ? null : body, headers), String.class);
    }

    private JsonNode body(ResponseEntity<String> response, int expectedStatus) throws Exception {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(expectedStatus);
        return response.getBody() == null ? json.createObjectNode() : json.readTree(response.getBody());
    }

    private static Connection owner() throws Exception {
        return DriverManager.getConnection(Containers.jdbcUrl("merchants"), "merchant_owner", "merchant_owner");
    }

    /** Decodes the newest outbox payload of this type for an aggregate (what Debezium would publish). */
    private static Object lastEvent(UUID aggregateId, String eventType) throws Exception {
        List<byte[]> payloads = new ArrayList<>();
        try (Connection c = owner(); PreparedStatement ps = c.prepareStatement(
                "SELECT payload FROM outbox WHERE aggregate_id = ? AND event_type = ? AND payload IS NOT NULL ORDER BY id")) {
            ps.setObject(1, aggregateId);
            ps.setString(2, eventType);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) payloads.add(rs.getBytes(1));
            }
        }
        assertThat(payloads).as("outbox events for " + aggregateId).isNotEmpty();
        try (KafkaAvroDeserializer d = new KafkaAvroDeserializer()) {
            d.configure(Map.of("schema.registry.url", REGISTRY, "specific.avro.reader", true, "avro.use.logical.type.converters", true), false);
            String topic = eventType.equals("MerchantState") ? "merchants.merchant.state.v1" : "merchants.webhook-endpoint.state.v1";
            return d.deserialize(topic, payloads.getLast());
        }
    }

    private static boolean lastEventIsTombstone(UUID aggregateId) throws Exception {
        try (Connection c = owner(); PreparedStatement ps = c.prepareStatement(
                "SELECT payload IS NULL FROM outbox WHERE aggregate_id = ? ORDER BY id DESC LIMIT 1")) {
            ps.setObject(1, aggregateId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }
}
