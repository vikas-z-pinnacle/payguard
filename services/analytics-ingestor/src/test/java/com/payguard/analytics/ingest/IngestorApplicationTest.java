package com.payguard.analytics.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.payguard.analytics.core.Topics;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.AnalyticsEvents.Pay;
import com.payguard.test.ClickHouseTestServer;
import com.payguard.test.Containers;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The deployable as configured: all four topics, real Kafka and ClickHouse, health and metrics. */
@AutoConfigureObservability // metrics export is off in tests by default
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IngestorApplicationTest {

    private static final String REGISTRY = "mock://ingestor-app";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("payguard.ingest.bootstrap-servers", () -> Containers.kafka().getBootstrapServers());
        r.add("payguard.ingest.schema-registry-url", () -> REGISTRY);
        r.add("payguard.ingest.consumers-per-topic", () -> "1");
        r.add("payguard.ingest.max-block-wait", () -> "200ms");
        r.add("payguard.clickhouse.url", ClickHouseTestServer::url);
    }

    @Autowired
    TestRestTemplate http;

    @Test
    void ingestsFromTheRealTopicAndReportsHealthAndFreshness() {
        UUID merchant = UUID.randomUUID();
        try (KafkaProducer<String, SpecificRecord> producer = AnalyticsEvents.producer(Containers.kafka().getBootstrapServers(), REGISTRY)) {
            Pay p = Pay.of(merchant, 4_200, Instant.now());
            producer.send(new ProducerRecord<>(Topics.PAYMENT_EVENTS, p.payment().toString(), AnalyticsEvents.authorized(p)));
            producer.send(new ProducerRecord<>(Topics.PAYMENT_EVENTS, p.payment().toString(), AnalyticsEvents.captured(p)));
        }

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(ClickHouseTestServer.query(
                "SELECT count() FROM payguard.payment_events WHERE merchant_id = '" + merchant + "'")).isEqualTo("2"));

        assertThat(http.getForObject("/actuator/health", String.class)).contains("\"status\":\"UP\"");
        String metrics = http.getForObject("/actuator/prometheus", String.class);
        assertThat(metrics).contains("payguard_ingest_rows_total{table=\"payment_events\",topic=\"payments.payment.events.v1\"}")
                .contains("payguard_ingest_freshness_seconds{topic=\"payments.payment.events.v1\"}");
    }
}
