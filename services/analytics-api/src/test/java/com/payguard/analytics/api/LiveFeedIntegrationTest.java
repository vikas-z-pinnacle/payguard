package com.payguard.analytics.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.analytics.core.Topics;
import com.payguard.events.common.FraudDecision;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.AnalyticsEvents.Pay;
import com.payguard.test.Containers;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** SSE live feed end to end: Kafka → broadcast consumer → hub → text/event-stream (ADR-0012). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LiveFeedIntegrationTest {

    private static final String SPEC = "dashboard/dashboard-v1.yaml";
    private static KafkaProducer<String, SpecificRecord> producer;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final ObjectMapper json = new ObjectMapper();

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        ApiTestSupport.properties(r);
        r.add("payguard.live.keepalive", () -> "1s");
    }

    @BeforeAll
    static void producer() {
        producer = AnalyticsEvents.producer(Containers.kafka().getBootstrapServers(), ApiTestSupport.REGISTRY);
    }

    @AfterAll
    static void close() {
        producer.close();
    }

    record Event(String name, String data) {}

    /** An open stream; lines are parsed into events on a background thread. */
    final class Stream implements AutoCloseable {
        final BlockingQueue<Event> events = new LinkedBlockingQueue<>();
        final HttpResponse<InputStream> response;
        final Thread reader;

        Stream(String token, String query) throws Exception {
            response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/dashboard/v1/analytics/live" + query))
                    .header("Authorization", "Bearer " + token).header("Accept", "text/event-stream").GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            reader = Thread.ofVirtual().start(() -> {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    String name = null;
                    StringBuilder data = new StringBuilder();
                    for (String line; (line = in.readLine()) != null; ) {
                        if (line.startsWith("event:")) name = line.substring(6).trim();
                        else if (line.startsWith("data:")) data.append(line.substring(5));
                        else if (line.isEmpty() && name != null) {
                            events.add(new Event(name, data.toString()));
                            name = null;
                            data.setLength(0);
                        }
                    }
                } catch (Exception closed) {
                    // stream closed by the test
                }
            });
        }

        @Override
        public void close() throws java.io.IOException {
            response.body().close();
            try {
                reader.join(Duration.ofSeconds(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void streamsFramesAndImmediateFraudAlertsForTheViewersTenantOnly() throws Exception {
        UUID mine = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        try (Stream stream = new Stream(ApiTestSupport.merchantUser(mine), "")) {
            assertThat(stream.response.statusCode()).isEqualTo(200);
            assertThat(stream.response.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("text/event-stream"));

            List<String> mineIds = new ArrayList<>();
            JsonNode frameWithData = null;
            JsonNode alert = null;
            long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
            // The broadcast consumer starts at "latest", so keep producing until it is assigned and we see data.
            while ((frameWithData == null || alert == null) && System.nanoTime() < deadline) {
                Pay p = Pay.of(mine, 2_500, Instant.now());
                mineIds.add("pay_" + p.payment().toString().replace("-", ""));
                send(Topics.PAYMENT_EVENTS, AnalyticsEvents.authorized(p));
                send(Topics.PAYMENT_EVENTS, AnalyticsEvents.captured(p));
                send(Topics.PAYMENT_EVENTS, AnalyticsEvents.authorized(Pay.of(other, 7_777, Instant.now())));
                send(Topics.FRAUD_DECISIONS, AnalyticsEvents.fraudDecision(Pay.of(mine, 900_000, Instant.now()).withScore(92),
                        FraudDecision.DECLINE, List.of("velocity_cards_per_ip_10m")));
                Event e;
                long drainUntil = System.nanoTime() + Duration.ofMillis(1500).toNanos();
                while (System.nanoTime() < drainUntil && (e = stream.events.poll(300, TimeUnit.MILLISECONDS)) != null) {
                    JsonNode body = json.readTree(e.data());
                    if (e.name().equals("frame") && body.at("/counters/attempts").asLong() > 0) frameWithData = body;
                    if (e.name().equals("fraud_alert")) alert = body;
                }
            }

            assertThat(frameWithData).as("a frame with counters").isNotNull();
            OpenApiContract.assertMatches(SPEC, "LiveFrame", frameWithData);
            assertThat(frameWithData.at("/counters/currency").asText()).isEqualTo("INR");
            frameWithData.get("sample").forEach(row -> {
                assertThat(row.get("merchant_id").asText()).isEqualTo(mine.toString());
                assertThat(mineIds).contains(row.get("payment_id").asText());
            });
            assertThat(alert).as("a fraud alert").isNotNull();
            OpenApiContract.assertMatches(SPEC, "FraudAlert", alert);
            assertThat(alert.get("merchant_id").asText()).isEqualTo(mine.toString());
            assertThat(alert.get("decision").asText()).isEqualTo("decline");
        }
    }

    @Test
    void atMostThreeStreamsPerUserAndClosingOneFreesASlot() throws Exception {
        UUID merchant = UUID.randomUUID();
        String token = ApiTestSupport.merchantUser(merchant);
        List<Stream> open = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                open.add(new Stream(token, ""));
                assertThat(open.getLast().response.statusCode()).isEqualTo(200);
            }
            HttpResponse<String> fourth = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/dashboard/v1/analytics/live"))
                    .header("Authorization", "Bearer " + token).header("Accept", "text/event-stream").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(fourth.statusCode()).isEqualTo(429);
            assertThat(fourth.body()).contains("\"too_many_streams\"");

            open.removeFirst().close();
            // The server notices the closed socket on its next write (keepalive every 1 s here) and releases the slot.
            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(500)).until(() -> {
                Stream again = new Stream(token, "");
                if (again.response.statusCode() == 200) {
                    open.add(again);
                    return true;
                }
                again.close();
                return false;
            });
        } finally {
            for (Stream s : open) s.close();
        }
    }

    @Test
    void merchantsCannotSubscribeToAnotherTenant() throws Exception {
        try (Stream s = new Stream(ApiTestSupport.merchantUser(UUID.randomUUID()), "?merchant_id=" + UUID.randomUUID())) {
            assertThat(s.response.statusCode()).isEqualTo(403);
        }
        try (Stream s = new Stream(TestKeys.dashboardToken("ops-1", TestKeys.PLATFORM, List.of("OPS_ANALYST")), "")) {
            assertThat(s.response.statusCode()).isEqualTo(200);
        }
    }

    private static void send(String topic, SpecificRecord event) {
        producer.send(new ProducerRecord<>(topic, UUID.randomUUID().toString(), event));
        producer.flush();
    }
}
