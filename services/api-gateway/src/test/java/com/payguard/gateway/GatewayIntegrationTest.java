package com.payguard.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.payguard.common.db.UuidV7;
import com.payguard.events.common.EventEnvelope;
import com.payguard.events.merchants.FallbackMode;
import com.payguard.events.merchants.FraudPolicy;
import com.payguard.events.merchants.MerchantState;
import com.payguard.events.merchants.MerchantStatus;
import com.payguard.gateway.api.HmacSignature;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.Containers;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The gateway as deployed, against real Redis (nonces, rate limits, sessions) and Kafka
 * (revocations). WireMock plays merchant-service, the upstream services and the OIDC provider.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayIntegrationTest {

    private static final WireMockServer MERCHANT = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    private static final WireMockServer UPSTREAM = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    private static final WireMockServer IDP = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    private static final String REGISTRY = "mock://gateway-tests";
    private static final String CLIENT_ID = "payguard-dashboard";
    private static final RSAKey IDP_KEY = rsaKey();

    @LocalServerPort
    int port;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).build();

    private static RSAKey rsaKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("idp-1").generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String issuer() {
        return IDP.baseUrl() + "/realms/payguard";
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws Exception {
        MERCHANT.start();
        UPSTREAM.start();
        IDP.start();
        // OIDC discovery, as Keycloak serves it; the gateway reads it at startup.
        IDP.stubFor(get(urlEqualTo("/realms/payguard/.well-known/openid-configuration")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("""
                        {"issuer":"%1$s","authorization_endpoint":"%1$s/protocol/openid-connect/auth",
                         "token_endpoint":"%1$s/protocol/openid-connect/token","end_session_endpoint":"%1$s/protocol/openid-connect/logout","jwks_uri":"%1$s/protocol/openid-connect/certs",
                         "response_types_supported":["code"],"subject_types_supported":["public"],
                         "id_token_signing_alg_values_supported":["RS256"]}""".formatted(issuer()))));
        IDP.stubFor(get(urlEqualTo("/realms/payguard/protocol/openid-connect/certs")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody(new JWKSet(IDP_KEY.toPublicJWK()).toString())));
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", Containers.kafka().getBootstrapServers()))) {
            if (!admin.listTopics().names().get().contains("merchants.merchant.state.v1")) {
                admin.createTopics(List.of(new NewTopic("merchants.merchant.state.v1", 1, (short) 1))).all().get();
            }
        }

        r.add("spring.data.redis.host", () -> Containers.redis().getHost());
        r.add("spring.data.redis.port", () -> Containers.redis().getMappedPort(6379));
        r.add("spring.data.redis.timeout", () -> "2s");
        r.add("server.servlet.session.cookie.secure", () -> "false"); // plain http in tests
        r.add("spring.security.oauth2.client.provider.payguard.issuer-uri", GatewayIntegrationTest::issuer);
        r.add("spring.security.oauth2.client.registration.payguard.client-secret", () -> "s3cret");
        for (String service : List.of("payment", "ledger", "merchant", "notification", "analytics")) {
            r.add("payguard.gateway.upstreams." + service, UPSTREAM::baseUrl);
        }
        r.add("payguard.gateway.merchant-service-url", MERCHANT::baseUrl);
        r.add("payguard.gateway.signing-key-pem", () -> TestKeys.privateKeyPem(TestKeys.GATEWAY));
        r.add("payguard.gateway.kafka-bootstrap-servers", () -> Containers.kafka().getBootstrapServers());
        r.add("payguard.gateway.schema-registry-url", () -> REGISTRY);
        r.add("payguard.gateway.pod-count", () -> "1");
    }

    @AfterAll
    static void stop() {
        MERCHANT.stop();
        UPSTREAM.stop();
        IDP.stop();
    }

    @BeforeEach
    void reset() {
        MERCHANT.resetAll();
        UPSTREAM.resetAll();
        UPSTREAM.stubFor(any(urlPathMatching("/.*")).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"object\":\"payment\"}")));
    }

    // ---- merchant API (HMAC) ------------------------------------------------------------------

    record Key(String id, String secret, UUID merchant) {}

    private Key newKey(String merchantStatus, String keyStatus, int ratePerSecond) {
        Key k = new Key("pk_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24), "sk_" + UUID.randomUUID(), UUID.randomUUID());
        stubCredentials(k, merchantStatus, keyStatus, ratePerSecond);
        return k;
    }

    private void stubCredentials(Key k, String merchantStatus, String keyStatus, int ratePerSecond) {
        MERCHANT.stubFor(get(urlEqualTo("/internal/v1/api-keys/" + k.id() + "/credentials")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("""
                        {"key_id":"%s","merchant_id":"%s","mode":"test","scopes":["payments:write","read"],"status":"%s",
                         "secret":"%s","expires_at":null,"merchant_status":"%s","rate_limit_per_second":%d}"""
                        .formatted(k.id(), k.merchant(), keyStatus, k.secret(), merchantStatus, ratePerSecond))));
    }

    private HttpResponse<String> signed(Key k, String method, String path, String query, String body, Map<String, String> extra,
                                        long ts, String nonce) throws Exception {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String auth = HmacSignature.header(k.id(), k.secret(), method, path, query, ts, nonce, bytes);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path + (query == null ? "" : "?" + query)))
                .header("Authorization", auth).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(bytes));
        extra.forEach(b::header);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> signed(Key k, String method, String path, String body) throws Exception {
        return signed(k, method, path, null, body, Map.of(), Instant.now().getEpochSecond(), UUID.randomUUID().toString());
    }

    @Test
    void signedRequestIsForwardedWithAnInternalTokenAndOnlyAllowListedHeaders() throws Exception {
        Key k = newKey("ACTIVE", "ACTIVE", 50);
        String body = "{\"amount\":1000,\"currency\":\"INR\"}";
        HttpResponse<String> r = signed(k, "POST", "/v1/payments", "expand=risk", body, Map.of(
                "Idempotency-Key", "idem-1", "CloudFront-Viewer-Country", "IN",
                "X-PayGuard-Merchant-Id", UUID.randomUUID().toString(), "X-PayGuard-Ip-Country", "US"),
                Instant.now().getEpochSecond(), UUID.randomUUID().toString());

        assertThat(r.statusCode()).isEqualTo(201);
        assertThat(r.headers().firstValue("RateLimit-Limit")).contains("100");
        LoggedRequest forwarded = UPSTREAM.findAll(anyRequestedFor(urlPathEqualTo("/v1/payments"))).getFirst();
        assertThat(forwarded.getBodyAsString()).isEqualTo(body);
        assertThat(forwarded.getUrl()).isEqualTo("/v1/payments?expand=risk");
        assertThat(forwarded.getHeader("Idempotency-Key")).isEqualTo("idem-1");
        assertThat(forwarded.getHeader("X-PayGuard-Ip-Country")).as("from the trusted CDN header, not the client's").isEqualTo("IN");
        assertThat(forwarded.containsHeader("X-PayGuard-Merchant-Id")).isFalse();

        JWTClaimsSet claims = verifiedInternalToken(forwarded);
        assertThat(claims.getStringClaim("merchant_id")).isEqualTo(k.merchant().toString());
        assertThat(claims.getStringListClaim("scopes")).containsExactlyInAnyOrder("payments:write", "read");
        assertThat(claims.getStringClaim("auth_type")).isEqualTo("api_key");
        assertThat(claims.getBooleanClaim("livemode")).isFalse();
        assertThat(claims.getExpirationTime().toInstant()).isBefore(Instant.now().plusSeconds(61));
    }

    @Test
    void forgedStaleReplayedOrUnknownRequestsGetOneGeneric401() throws Exception {
        Key k = newKey("ACTIVE", "ACTIVE", 50);
        // Tampered body: signed for one body, sent with another.
        String auth = HmacSignature.header(k.id(), k.secret(), "POST", "/v1/payments", null, Instant.now().getEpochSecond(),
                UUID.randomUUID().toString(), "{\"amount\":1}".getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> tampered = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/payments"))
                .header("Authorization", auth).POST(HttpRequest.BodyPublishers.ofString("{\"amount\":100000}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertProblem(tampered, 401, "unauthorized");

        assertProblem(signed(k, "GET", "/v1/payments", null, null, Map.of(), Instant.now().minusSeconds(400).getEpochSecond(),
                UUID.randomUUID().toString()), 401, "unauthorized");
        String nonce = UUID.randomUUID().toString();
        assertThat(signed(k, "GET", "/v1/payments", null, null, Map.of(), Instant.now().getEpochSecond(), nonce).statusCode()).isEqualTo(201);
        assertProblem(signed(k, "GET", "/v1/payments", null, null, Map.of(), Instant.now().getEpochSecond(), nonce), 401, "unauthorized");

        Key unknown = new Key("pk_test_" + "Z".repeat(24), "sk_x", UUID.randomUUID());
        MERCHANT.stubFor(get(urlEqualTo("/internal/v1/api-keys/" + unknown.id() + "/credentials")).willReturn(aResponse().withStatus(404)));
        assertProblem(signed(unknown, "GET", "/v1/payments", null), 401, "unauthorized");
        assertProblem(client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/payments")).GET().build(),
                HttpResponse.BodyHandlers.ofString()), 401, "unauthorized");
        assertThat(UPSTREAM.findAll(anyRequestedFor(urlPathMatching("/.*")))).hasSize(1); // only the one valid request got through
    }

    @Test
    void rateLimitIsEnforcedPerKeyWithRetryAfter() throws Exception {
        Key k = newKey("ACTIVE", "ACTIVE", 1); // 1/s sustained, burst 2
        assertThat(signed(k, "POST", "/v1/payments", "{}").statusCode()).isEqualTo(201);
        assertThat(signed(k, "POST", "/v1/payments", "{}").statusCode()).isEqualTo(201);
        HttpResponse<String> limited = signed(k, "POST", "/v1/payments", "{}");
        assertProblem(limited, 429, "rate_limited");
        assertThat(limited.headers().firstValue("Retry-After")).isPresent();
        assertThat(limited.headers().firstValue("RateLimit-Remaining")).contains("0");
        // Reads have their own bucket.
        assertThat(signed(k, "GET", "/v1/payments", null).statusCode()).isEqualTo(201);
    }

    @Test
    void suspendedMerchantsAreRefusedAndMerchantServiceOutagesAre503() throws Exception {
        assertProblem(signed(newKey("SUSPENDED", "ACTIVE", 50), "GET", "/v1/payments", null), 403, "merchant_suspended");

        Key k = new Key("pk_test_" + "Q".repeat(24), "sk_q", UUID.randomUUID());
        MERCHANT.stubFor(get(urlEqualTo("/internal/v1/api-keys/" + k.id() + "/credentials")).willReturn(aResponse().withStatus(503)));
        HttpResponse<String> r = signed(k, "GET", "/v1/payments", null);
        assertProblem(r, 503, "auth_unavailable");
        assertThat(json.readTree(r.body()).get("retryable").asBoolean()).isTrue();

        assertProblem(signed(newKey("ACTIVE", "ACTIVE", 50), "GET", "/v1/internal-stuff", null), 404, "route_not_found");
    }

    @Test
    void revokedKeysStopWorkingWithinSecondsNotMinutes() throws Exception {
        Key k = newKey("ACTIVE", "ACTIVE", 50);
        assertThat(signed(k, "GET", "/v1/payments", null).statusCode()).isEqualTo(201); // now cached for 5 minutes

        stubCredentials(k, "ACTIVE", "REVOKED", 50);
        assertThat(signed(k, "GET", "/v1/payments", null).statusCode()).as("still cached").isEqualTo(201);

        try (KafkaProducer<String, SpecificRecord> producer = AnalyticsEvents.producer(Containers.kafka().getBootstrapServers(), REGISTRY)) {
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
                // The broadcast consumer starts at "latest": keep publishing until it has its partition.
                producer.send(new ProducerRecord<>("merchants.merchant.state.v1", k.merchant().toString(), merchantState(k.merchant(), k.id())));
                producer.flush();
                assertThat(signed(k, "GET", "/v1/payments", null).statusCode()).isEqualTo(401);
            });
        }
    }

    // ---- dashboard BFF (OIDC) ---------------------------------------------------------------------

    @Test
    void dashboardApiWithoutASessionIs401ProblemJsonNotARedirect() throws Exception {
        HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/dashboard/v1/me")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertProblem(r, 401, "unauthorized");
    }

    @Test
    void oidcLoginGivesASessionCookieAndRequestsCarryTheMembershipRole() throws Exception {
        UUID merchant = UUID.randomUUID();
        String subject = "user-" + UUID.randomUUID();
        MERCHANT.stubFor(get(urlEqualTo("/internal/v1/members/" + subject + "/merchants")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody("[{\"merchant_id\":\"%s\",\"display_name\":\"Acme\",\"role\":\"MERCHANT_ADMIN\"}]".formatted(merchant))));
        Browser browser = login(subject, List.of());

        HttpResponse<String> me = browser.get("/dashboard/v1/me");
        assertThat(me.statusCode()).isEqualTo(200);
        JsonNode meBody = json.readTree(me.body());
        OpenApiContract.assertResponse("dashboard/dashboard-v1.yaml", "/dashboard/v1/me", "get", 200, meBody);
        assertThat(meBody.at("/merchants/0/merchant_id").asText()).isEqualTo(merchant.toString());
        assertThat(browser.cookie("PG_SESSION")).as("HttpOnly session cookie").isNotNull();

        assertThat(browser.get("/dashboard/v1/analytics/summary?from=2026-12-01T00:00:00Z&to=2026-12-02T00:00:00Z").statusCode()).isEqualTo(201);
        JWTClaimsSet claims = verifiedInternalToken(UPSTREAM.findAll(anyRequestedFor(urlPathEqualTo("/dashboard/v1/analytics/summary"))).getFirst());
        assertThat(claims.getSubject()).isEqualTo(subject);
        assertThat(claims.getStringClaim("merchant_id")).isEqualTo(merchant.toString());
        assertThat(claims.getStringListClaim("roles")).containsExactly("MERCHANT_ADMIN");
        assertThat(claims.getStringClaim("auth_type")).isEqualTo("session");

        // State-changing requests need the double-submit CSRF token.
        assertProblem(browser.post("/dashboard/v1/merchant/api-keys", "{\"mode\":\"test\",\"scopes\":[\"read\"]}", false), 403,
                "csrf_or_access_denied");
        assertThat(browser.post("/dashboard/v1/merchant/api-keys", "{\"mode\":\"test\",\"scopes\":[\"read\"]}", true).statusCode()).isEqualTo(201);

        // Logout ends the gateway session and hands back the IdP end-session URL (RP-initiated logout),
        // so the next sign-in is not silently completed by the IdP's SSO session.
        HttpResponse<String> logout = browser.post("/logout", "", true);
        assertThat(logout.statusCode()).isEqualTo(200);
        String logoutUrl = json.readTree(logout.body()).get("logout_url").asText();
        assertThat(logoutUrl).startsWith(issuer() + "/protocol/openid-connect/logout?")
                .contains("id_token_hint=").contains("client_id=")
                .contains("post_logout_redirect_uri=http://localhost:" + port + "/");
        assertThat(browser.get("/dashboard/v1/me").statusCode()).isEqualTo(401);
    }

    @Test
    void opsUsersActPlatformWideAndTheLiveFeedStreamsThroughTheGateway() throws Exception {
        UPSTREAM.stubFor(get(urlPathEqualTo("/dashboard/v1/analytics/live")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody("event: frame\ndata: {\"n\":1}\n\nevent: frame\ndata: {\"n\":2}\n\n")
                .withChunkedDribbleDelay(4, 400)));
        Browser ops = login("ops-" + UUID.randomUUID(), List.of("OPS_ANALYST"));

        HttpResponse<InputStream> stream = ops.stream("/dashboard/v1/analytics/live");
        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(stream.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("text/event-stream"));
        StringBuilder received = new StringBuilder();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(stream.body(), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) received.append(line).append('\n');
        }
        assertThat(received.toString()).contains("data: {\"n\":1}").contains("data: {\"n\":2}");

        JWTClaimsSet claims = verifiedInternalToken(UPSTREAM.findAll(anyRequestedFor(urlPathEqualTo("/dashboard/v1/analytics/live"))).getFirst());
        assertThat(claims.getStringClaim("merchant_id")).isEqualTo(TestKeys.PLATFORM.toString());
        assertThat(claims.getStringListClaim("roles")).containsExactly("OPS_ANALYST");
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** A cookie-keeping client (what the browser does). */
    final class Browser {
        final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).cookieHandler(cookies)
                .followRedirects(HttpClient.Redirect.NEVER).build();

        HttpResponse<String> get(String path) throws Exception {
            return http.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<InputStream> stream(String path) throws Exception {
            return http.send(HttpRequest.newBuilder(uri(path)).header("Accept", "text/event-stream").GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
        }

        HttpResponse<String> post(String path, String body, boolean withCsrf) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (withCsrf) {
                HttpCookie csrf = cookie("PG_CSRF");
                assertThat(csrf).as("PG_CSRF cookie").isNotNull();
                b.header("X-CSRF-Token", csrf.getValue());
            }
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpCookie cookie(String name) {
            return cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals(name)).findFirst().orElse(null);
        }

        URI uri(String path) {
            return URI.create("http://localhost:" + port + path);
        }
    }

    /** Authorization-code flow against the WireMock IdP: authorize redirect → code → token → session. */
    private Browser login(String subject, List<String> platformRoles) throws Exception {
        Browser b = new Browser();
        HttpResponse<String> start = b.get("/oauth2/authorization/payguard");
        assertThat(start.statusCode()).isEqualTo(302);
        URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
        assertThat(authorize.toString()).startsWith(issuer() + "/protocol/openid-connect/auth");
        Map<String, String> q = query(authorize.getRawQuery());
        assertThat(q).containsKeys("state", "nonce", "redirect_uri", "code_challenge");
        assertThat(q).containsEntry("code_challenge_method", "S256"); // PKCE even for the confidential client

        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer()).subject(subject).audience(CLIENT_ID)
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(300))).claim("nonce", q.get("nonce"))
                .claim("email", subject + "@example.com").claim("name", "Test User").claim("payguard_roles", platformRoles).build();
        SignedJWT idToken = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(IDP_KEY.getKeyID()).build(), claims);
        idToken.sign(new RSASSASigner(IDP_KEY));
        IDP.stubFor(post(urlEqualTo("/realms/payguard/protocol/openid-connect/token")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("""
                        {"access_token":"at-%s","token_type":"Bearer","expires_in":300,"id_token":"%s"}"""
                        .formatted(UUID.randomUUID(), idToken.serialize()))));

        HttpResponse<String> callback = b.get("/login/oauth2/code/payguard?code=code-1&state="
                + java.net.URLEncoder.encode(q.get("state"), StandardCharsets.UTF_8));
        assertThat(callback.statusCode()).as(callback.body()).isEqualTo(302);
        assertThat(callback.headers().firstValue("Location").orElseThrow()).doesNotContain("error");
        return b;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            out.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private JWTClaimsSet verifiedInternalToken(LoggedRequest request) throws Exception {
        String token = request.getHeader("Authorization").substring("Bearer ".length());
        SignedJWT jwt = SignedJWT.parse(token);
        assertThat(jwt.verify(new ECDSAVerifier(TestKeys.GATEWAY.toECPublicKey()))).isTrue();
        assertThat(jwt.getJWTClaimsSet().getIssuer()).isEqualTo("payguard-gateway");
        return jwt.getJWTClaimsSet();
    }

    private void assertProblem(HttpResponse<String> r, int status, String code) throws Exception {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(status);
        assertThat(r.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).contains("problem+json"));
        assertThat(json.readTree(r.body()).get("code").asText()).isEqualTo(code);
    }

    private static MerchantState merchantState(UUID merchant, String revokedKey) {
        return MerchantState.newBuilder()
                .setEnvelope(EventEnvelope.newBuilder().setEventId(UuidV7.generate(Clock.systemUTC())).setEventType("MerchantState")
                        .setEventVersion(1).setOccurredAt(Instant.now()).setMerchantId(merchant).setAggregateId(merchant)
                        .setAggregateVersion(2).setProducer("test").build())
                .setMerchantId(merchant).setStatus(MerchantStatus.ACTIVE).setDisplayName("Acme").setCountry("IN").setDefaultCurrency("INR")
                .setFraudPolicy(FraudPolicy.newBuilder().setFallbackMode(FallbackMode.THRESHOLD).setFallbackThresholdMinor(20_000)
                        .setReviewScore(60).setDeclineScore(85).build())
                .setPayoutsEnabled(false).setRateLimitPerSecond(50).setRevokedApiKeyIds(List.of(revokedKey)).setUpdatedAt(Instant.now())
                .build();
    }
}
