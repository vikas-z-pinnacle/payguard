package com.payguard.notification;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.payguard.common.db.UuidV7;
import com.payguard.events.common.EventEnvelope;
import com.payguard.events.merchants.EndpointStatus;
import com.payguard.events.merchants.WebhookEndpointState;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.AnalyticsEvents.Pay;
import com.payguard.test.Containers;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Kafka → projection/fan-out → Postgres → signed HTTP delivery to a merchant endpoint (WireMock),
 * with merchant-service (signing secrets) as a second WireMock.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class NotificationIntegrationTest {

    private static final String REGISTRY = "mock://notification-tests";
    private static final String SECRET = "whsec_test_current";
    private static final WireMockServer MERCHANT_ENDPOINT = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    private static final WireMockServer MERCHANT_SERVICE = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    private static final AtomicLong VERSION = new AtomicLong(1);
    private static KafkaProducer<String, SpecificRecord> producer;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        MERCHANT_ENDPOINT.start();
        MERCHANT_SERVICE.start();
        r.add("spring.datasource.url", () -> Containers.jdbcUrl("notifications"));
        r.add("spring.kafka.bootstrap-servers", () -> Containers.kafka().getBootstrapServers());
        r.add("payguard.schema-registry.url", () -> REGISTRY);
        r.add("payguard.schema-registry.auto-register", () -> "true");
        r.add("payguard.internal-auth.public-key-pem", () -> TestKeys.publicKeyPem(TestKeys.GATEWAY));
        r.add("payguard.notification.merchant-service-url", MERCHANT_SERVICE::baseUrl);
        r.add("payguard.notification.allow-private-networks", () -> "true"); // WireMock runs on localhost
        r.add("payguard.notification.idle-poll", () -> "100ms");
    }

    @BeforeAll
    static void topicsAndProducer() throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", Containers.kafka().getBootstrapServers()))) {
            var existing = admin.listTopics().names().get();
            List<NewTopic> topics = List.of("merchants.webhook-endpoint.state.v1", "payments.payment.events.v1", "payments.payout.events.v1",
                            "notifications.webhook-delivery.events.v1").stream()
                    .filter(t -> !existing.contains(t)).map(t -> new NewTopic(t, 1, (short) 1)).toList();
            admin.createTopics(topics).all().get();
        }
        producer = AnalyticsEvents.producer(Containers.kafka().getBootstrapServers(), REGISTRY);
    }

    @AfterAll
    static void close() {
        producer.close();
        MERCHANT_ENDPOINT.stop();
        MERCHANT_SERVICE.stop();
    }

    @Autowired
    TestRestTemplate http;

    @Autowired
    BacklogMetrics backlogMetrics;

    @Autowired
    io.micrometer.core.instrument.MeterRegistry meters;

    private final ObjectMapper json = new ObjectMapper();
    private UUID merchant;
    private UUID endpoint;

    @BeforeEach
    void setUp() {
        MERCHANT_ENDPOINT.resetAll();
        MERCHANT_SERVICE.resetAll();
        merchant = UUID.randomUUID();
        endpoint = UuidV7.generate(Clock.systemUTC());
        MERCHANT_SERVICE.stubFor(get(urlPathMatching("/internal/v1/webhook-endpoints/.*/signing-secrets")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("""
                        {"endpoint_id":"%s","secret_version":1,"current":"%s","previous":null,"previous_expires_at":null}"""
                        .formatted(endpoint, SECRET))));
    }

    @Test
    void capturedPaymentIsDeliveredOnceSignedAndInThePublicShape() throws Exception {
        String path = "/hooks/" + endpoint;
        MERCHANT_ENDPOINT.stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(200).withBody("ok")));
        registerEndpoint(path, List.of("payment.captured"));

        Pay p = Pay.of(merchant, 14_999, Instant.now());
        var captured = AnalyticsEvents.captured(p);
        send("payments.payment.events.v1", p.payment().toString(), AnalyticsEvents.authorized(p)); // not subscribed
        send("payments.payment.events.v1", p.payment().toString(), captured);
        send("payments.payment.events.v1", p.payment().toString(), captured);                       // redelivered by Kafka

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(MERCHANT_ENDPOINT.findAll(postRequestedFor(urlEqualTo(path)))).hasSize(1));
        LoggedRequest request = MERCHANT_ENDPOINT.findAll(postRequestedFor(urlEqualTo(path))).getFirst();
        JsonNode body = json.readTree(request.getBodyAsString());
        OpenApiContract.assertMatches("public/payguard-v1.yaml", "Event", body);
        assertThat(body.get("type").asText()).isEqualTo("payment.captured");
        assertSignedWith(request, SECRET);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(deliveryStatus()).isEqualTo("SUCCEEDED"));
        // Still exactly one delivery after waiting a little longer (the duplicate event changed nothing).
        await().pollDelay(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(() -> true);
        assertThat(MERCHANT_ENDPOINT.findAll(postRequestedFor(urlEqualTo(path)))).hasSize(1);
        assertThat(count("SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = ?", endpoint)).isEqualTo(1);
    }

    @Test
    void failuresAreScheduledForRetryAndTheMerchantCanResendFromTheDashboard() throws Exception {
        String path = "/hooks/" + endpoint;
        MERCHANT_ENDPOINT.stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(500).withBody("database down")));
        registerEndpoint(path, List.of("*"));
        Pay p = Pay.of(merchant, 5_000, Instant.now());
        send("payments.payment.events.v1", p.payment().toString(), AnalyticsEvents.captured(p));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(single(
                "SELECT status || ':' || coalesce(last_http_status::text, '') FROM webhook_deliveries WHERE endpoint_id = ?"))
                .isEqualTo("FAILED_RETRYING:500"));
        Instant next = nextAttemptAt();
        assertThat(Duration.between(Instant.now(), next)).isBetween(Duration.ofSeconds(40), Duration.ofSeconds(70)); // ~1 min

        // Storm detection sees the retrying delivery (gauges behind the WebhookBacklogGrowing alert).
        backlogMetrics.refresh();
        assertThat(backlogMetrics.current().queued()).isGreaterThanOrEqualTo(1);
        // Spring Boot tests switch metric export off, so read the gauges from the registry (Prometheus: payguard_webhook_*).
        assertThat(meters.get("payguard.webhook.deliveries.queued").gauge().value()).isGreaterThanOrEqualTo(1);
        assertThat(meters.get("payguard.webhook.deliveries.due").gauge()).isNotNull();
        assertThat(meters.get("payguard.webhook.endpoints.circuit.open").gauge()).isNotNull();

        String token = TestKeys.dashboardToken("dev-1", merchant, List.of("MERCHANT_DEVELOPER"));
        JsonNode page = fetch(token, "/dashboard/v1/merchant/webhook-endpoints/" + endpoint + "/deliveries", 200);
        JsonNode delivery = page.at("/data/0");
        OpenApiContract.assertMatches("dashboard/dashboard-v1.yaml", "WebhookDelivery", delivery);
        assertThat(delivery.get("status").asText()).isEqualTo("failed_retrying");
        assertThat(delivery.get("last_http_status").asInt()).as(page.toString()).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM webhook_attempts WHERE response_excerpt = 'database down'")).isGreaterThanOrEqualTo(1);

        // The merchant fixes their server and resends instead of waiting for the next retry.
        MERCHANT_ENDPOINT.stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(204)));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        ResponseEntity<String> resend = http.exchange("/dashboard/v1/merchant/webhook-endpoints/" + endpoint + "/deliveries/"
                + delivery.get("delivery_id").asText() + "/resend", HttpMethod.POST, new HttpEntity<>(headers), String.class);
        assertThat(resend.getStatusCode().value()).isEqualTo(202);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(deliveryStatus()).isEqualTo("SUCCEEDED"));

        // Another merchant can't see this endpoint's log.
        fetch(TestKeys.dashboardToken("dev-2", UUID.randomUUID(), List.of("MERCHANT_DEVELOPER")),
                "/dashboard/v1/merchant/webhook-endpoints/" + endpoint + "/deliveries", 404);
    }

    @Test
    void rotationSignsWithBothSecretsAndDeletionCancelsPendingDeliveries() throws Exception {
        String path = "/hooks/" + endpoint;
        MERCHANT_SERVICE.stubFor(get(urlPathMatching("/internal/v1/webhook-endpoints/.*/signing-secrets")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("""
                        {"endpoint_id":"%s","secret_version":2,"current":"whsec_new","previous":"whsec_old",
                         "previous_expires_at":"%s"}""".formatted(endpoint, Instant.now().plus(Duration.ofHours(24))))));
        MERCHANT_ENDPOINT.stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(200)));
        registerEndpoint(path, List.of("payment.captured"), 2);
        Pay p = Pay.of(merchant, 700, Instant.now());
        send("payments.payment.events.v1", p.payment().toString(), AnalyticsEvents.captured(p));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(MERCHANT_ENDPOINT.findAll(postRequestedFor(urlEqualTo(path)))).hasSize(1));
        LoggedRequest request = MERCHANT_ENDPOINT.findAll(postRequestedFor(urlEqualTo(path))).getFirst();
        assertSignedWith(request, "whsec_new");
        assertSignedWith(request, "whsec_old");

        // Endpoint now failing, then deleted: the pending retry is canceled, nothing more is sent.
        MERCHANT_ENDPOINT.stubFor(post(urlEqualTo(path)).willReturn(aResponse().withStatus(503)));
        Pay p2 = Pay.of(merchant, 800, Instant.now());
        send("payments.payment.events.v1", p2.payment().toString(), AnalyticsEvents.captured(p2));
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(count(
                "SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = ? AND status = 'FAILED_RETRYING'", endpoint)).isEqualTo(1));
        producer.send(new ProducerRecord<>("merchants.webhook-endpoint.state.v1", endpoint.toString(), null));
        producer.flush();
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(count(
                "SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = ? AND status = 'CANCELED'", endpoint)).isEqualTo(1));
    }

    // ---- helpers -------------------------------------------------------------------------------

    private void registerEndpoint(String path, List<String> events) throws Exception {
        registerEndpoint(path, events, 1);
    }

    private void registerEndpoint(String path, List<String> events, int secretVersion) throws Exception {
        WebhookEndpointState state = WebhookEndpointState.newBuilder()
                .setEnvelope(EventEnvelope.newBuilder().setEventId(UuidV7.generate(Clock.systemUTC())).setEventType("WebhookEndpointState")
                        .setEventVersion(1).setOccurredAt(Instant.now()).setMerchantId(merchant).setAggregateId(endpoint)
                        .setAggregateVersion(VERSION.incrementAndGet()).setProducer("test").build())
                .setEndpointId(endpoint).setMerchantId(merchant).setUrl(MERCHANT_ENDPOINT.baseUrl() + path).setEnabledEvents(events)
                .setStatus(EndpointStatus.ENABLED).setSecretVersion(secretVersion).setUpdatedAt(Instant.now()).build();
        send("merchants.webhook-endpoint.state.v1", endpoint.toString(), state);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(count("SELECT count(*) FROM endpoint_projection WHERE endpoint_id = ? AND status = 'ENABLED'", endpoint)).isEqualTo(1));
    }

    private static void send(String topic, String key, SpecificRecord event) {
        producer.send(new ProducerRecord<>(topic, key, event));
        producer.flush();
    }

    private static void assertSignedWith(LoggedRequest request, String secret) throws Exception {
        String header = request.getHeader("PayGuard-Signature");
        String t = header.substring(2, header.indexOf(','));
        assertThat(Math.abs(Instant.now().getEpochSecond() - Long.parseLong(t))).isLessThan(60);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = HexFormat.of().formatHex(mac.doFinal((t + "." + request.getBodyAsString()).getBytes(StandardCharsets.UTF_8)));
        assertThat(header).contains("v1=" + expected);
    }

    private JsonNode fetch(String token, String path, int status) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        ResponseEntity<String> r = http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        return json.readTree(r.getBody());
    }

    private String deliveryStatus() throws Exception {
        return single("SELECT status FROM webhook_deliveries WHERE endpoint_id = ?");
    }

    private Instant nextAttemptAt() throws Exception {
        try (Connection c = owner(); PreparedStatement ps = c.prepareStatement("SELECT next_attempt_at FROM webhook_deliveries WHERE endpoint_id = ?")) {
            ps.setObject(1, endpoint);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getTimestamp(1).toInstant();
            }
        }
    }

    private String single(String sql) throws Exception {
        try (Connection c = owner(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, endpoint);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static int count(String sql, Object... args) throws Exception {
        try (Connection c = owner(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static Connection owner() throws Exception {
        return DriverManager.getConnection(Containers.jdbcUrl("notifications"), "notification_owner", "notification_owner");
    }
}
