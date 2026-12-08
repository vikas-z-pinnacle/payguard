package com.payguard.analytics.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.clickhouse.client.api.Client;
import com.payguard.analytics.core.ClickHouseConfig;
import com.payguard.analytics.core.GenericAvro;
import com.payguard.analytics.ingest.adapter.out.ClickHouseRowSink;
import com.payguard.analytics.ingest.adapter.out.KafkaDeadLetters;
import com.payguard.analytics.ingest.application.IngestLoop;
import com.payguard.analytics.ingest.application.IngestPorts.IngestMetrics;
import com.payguard.analytics.ingest.application.IngestPorts.RowSink;
import com.payguard.analytics.ingest.domain.IngestTopic;
import com.payguard.events.common.FraudDecision;
import com.payguard.events.notifications.DeliveryOutcome;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.AnalyticsEvents.Pay;
import com.payguard.test.ClickHouseTestServer;
import com.payguard.test.Containers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

/**
 * Real Kafka and ClickHouse (with the production migrations and the payguard_ingest role).
 * Each test uses its own topics, consumer group and merchant, so tests don't see each other.
 */
class IngestorClickHouseTest {

    private static final String REGISTRY = "mock://ingestor-it";
    private static final Instant DAY = Instant.parse("2026-02-17T09:00:00Z");

    private static Client clickHouse;
    private static KafkaProducer<String, SpecificRecord> producer;
    private static Producer<byte[], byte[]> rawProducer;
    private final List<Thread> threads = new ArrayList<>();
    private final List<IngestLoop> loops = new ArrayList<>();

    /** Thrown by a sink to simulate the process dying right after ClickHouse acknowledged an insert. */
    static final class SimulatedCrash extends Error {
        private static final long serialVersionUID = 1L;
    }

    @BeforeAll
    static void start() {
        clickHouse = new ClickHouseConfig(ClickHouseTestServer.url(), "ingest", "ingest_pw", "payguard", Duration.ofSeconds(3), 5)
                .newClient("ingestor-test");
        producer = AnalyticsEvents.producer(Containers.kafka().getBootstrapServers(), REGISTRY);
        Map<String, Object> raw = new HashMap<>();
        raw.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, Containers.kafka().getBootstrapServers());
        rawProducer = new KafkaProducer<>(raw, new ByteArraySerializer(), new ByteArraySerializer());
    }

    @AfterAll
    static void close() {
        producer.close();
        rawProducer.close();
        clickHouse.close();
    }

    @AfterEach
    void stopLoops() throws InterruptedException {
        loops.forEach(IngestLoop::stop);
        for (Thread t : threads) t.join(Duration.ofSeconds(10));
    }

    @Test
    void allFourTopicsLandInTheirTablesAndRollups() {
        UUID merchant = UUID.randomUUID();
        Map<IngestTopic, String> topics = new HashMap<>();
        for (IngestTopic t : IngestTopic.values()) topics.put(t, newTopic(t.topic()));

        Pay p1 = Pay.of(merchant, 14_999, DAY);
        Pay p2 = Pay.of(merchant, 900_000, DAY.plusSeconds(5)).withScore(93);
        Pay p3 = Pay.of(merchant, 5_000, DAY.plusSeconds(10));
        send(topics.get(IngestTopic.PAYMENTS), AnalyticsEvents.authorized(p1), AnalyticsEvents.captured(p1),
                AnalyticsEvents.declinedByFraud(p2),
                AnalyticsEvents.authorized(p3), AnalyticsEvents.captured(p3), AnalyticsEvents.refunded(p3, 2_000));
        send(topics.get(IngestTopic.FRAUD), AnalyticsEvents.fraudDecision(p2, FraudDecision.DECLINE, List.of("velocity_cards_per_ip_10m")));
        send(topics.get(IngestTopic.LEDGER), AnalyticsEvents.captureEntry(p1, 300));
        // webhook_deliveries keeps 90 days and ClickHouse drops already-expired rows on insert: use today.
        send(topics.get(IngestTopic.WEBHOOKS), AnalyticsEvents.webhookAttempt(merchant, Instant.now(), 200, DeliveryOutcome.SUCCEEDED));

        String group = "it-" + UUID.randomUUID();
        topics.forEach((mapping, topic) -> run(newLoop(topic, mapping, group, sink())));

        String m = "'" + merchant + "'";
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(ClickHouseTestServer.query("SELECT count() FROM payguard.payment_events WHERE merchant_id = " + m)).isEqualTo("6");
            assertThat(ClickHouseTestServer.query("SELECT count() FROM payguard.fraud_decisions WHERE merchant_id = " + m)).isEqualTo("1");
            assertThat(ClickHouseTestServer.query("SELECT count() FROM payguard.ledger_lines WHERE merchant_id = " + m)).isEqualTo("3");
            assertThat(ClickHouseTestServer.query("SELECT count() FROM payguard.webhook_deliveries WHERE merchant_id = " + m)).isEqualTo("1");
        });
        assertThat(ClickHouseTestServer.query("""
                SELECT sum(attempts), sum(approved), sum(fraud_declined), sum(captured_minor), sum(refunded_minor)
                FROM payguard.merchant_minute_stats WHERE merchant_id = %s""".formatted(m)))
                .isEqualTo("3\t2\t1\t19999\t2000");
        assertThat(ClickHouseTestServer.query("SELECT status FROM payguard.payments_latest FINAL WHERE payment_id = '" + p3.payment() + "'"))
                .isEqualTo("PARTIALLY_REFUNDED");
    }

    @Test
    void crashAfterInsertBeforeCommitDoesNotDoubleCount() throws InterruptedException {
        UUID merchant = UUID.randomUUID();
        String topic = newTopic("payments.payment.events.v1");
        String group = "it-" + UUID.randomUUID();
        for (int i = 0; i < 5; i++) send(topic, AnalyticsEvents.authorized(Pay.of(merchant, 1_000 + i, DAY.plusSeconds(i))));

        // Owner A writes its first block to ClickHouse, then "dies" before committing the offset.
        AtomicBoolean crashed = new AtomicBoolean();
        RowSink real = sink();
        RowSink crashing = (table, rows, token) -> {
            real.insert(table, rows, token);
            crashed.set(true);
            throw new SimulatedCrash();
        };
        Thread a = run(newLoop(topic, IngestTopic.PAYMENTS, group, crashing));
        await().atMost(Duration.ofSeconds(30)).untilTrue(crashed);
        a.join(Duration.ofSeconds(10));
        String m = "'" + merchant + "'";
        assertThat(ClickHouseTestServer.query("SELECT count() FROM payguard.payment_events WHERE merchant_id = " + m)).isEqualTo("5");

        // More events arrive; owner B's first poll now covers all 8 records.
        for (int i = 5; i < 8; i++) send(topic, AnalyticsEvents.authorized(Pay.of(merchant, 1_000 + i, DAY.plusSeconds(i))));
        run(newLoop(topic, IngestTopic.PAYMENTS, group, sink()));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(committedOffset(group, topic)).isEqualTo(8L));
        assertThat(ClickHouseTestServer.query("SELECT count() FROM payguard.payment_events WHERE merchant_id = " + m)).isEqualTo("8");
        assertThat(ClickHouseTestServer.query("SELECT sum(attempts) FROM payguard.merchant_minute_stats WHERE merchant_id = " + m))
                .as("rollups are deduplicated too").isEqualTo("8");
    }

    @Test
    void unreadableRecordsGoToTheDeadLetterTopicUnchanged() {
        UUID merchant = UUID.randomUUID();
        String topic = newTopic("payments.payment.events.v1");
        String dlt = newTopic(topic + ".dlt", topic + ".dlt");
        send(topic, AnalyticsEvents.authorized(Pay.of(merchant, 100, DAY)));
        rawProducer.send(new ProducerRecord<>(topic, "k".getBytes(StandardCharsets.UTF_8), "not avro".getBytes(StandardCharsets.UTF_8)));
        send(topic, AnalyticsEvents.authorized(Pay.of(merchant, 200, DAY)));
        rawProducer.flush();

        run(newLoop(topic, IngestTopic.PAYMENTS, "it-" + UUID.randomUUID(), sink()));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(ClickHouseTestServer.query(
                "SELECT count() FROM payguard.payment_events WHERE merchant_id = '" + merchant + "'")).isEqualTo("2"));
        ConsumerRecord<byte[], byte[]> dead = readOne(dlt);
        assertThat(new String(dead.value(), StandardCharsets.UTF_8)).isEqualTo("not avro");
        assertThat(new String(dead.headers().lastHeader("x-dlt-original-topic").value(), StandardCharsets.UTF_8)).isEqualTo(topic);
        assertThat(new String(dead.headers().lastHeader("x-dlt-reason").value(), StandardCharsets.UTF_8)).contains("Undecodable");
    }

    @Test
    void clickHouseOutagePausesAndResumesWithoutLossOrDuplicates() {
        UUID merchant = UUID.randomUUID();
        String topic = newTopic("payments.payment.events.v1");
        run(newLoop(topic, IngestTopic.PAYMENTS, "it-" + UUID.randomUUID(), sink()));
        String containerId = ClickHouseTestServer.container().getContainerId();

        DockerClientFactory.instance().client().pauseContainerCmd(containerId).exec();
        try {
            for (int i = 0; i < 4; i++) send(topic, AnalyticsEvents.authorized(Pay.of(merchant, 10 + i, DAY.plusSeconds(i))));
            // Long enough for at least one insert to time out (3 s socket timeout) and back off.
            await().pollDelay(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(6)).until(() -> true);
        } finally {
            DockerClientFactory.instance().client().unpauseContainerCmd(containerId).exec();
        }

        String m = "'" + merchant + "'";
        await().atMost(Duration.ofSeconds(40)).untilAsserted(() ->
                assertThat(ClickHouseTestServer.query("SELECT count() FROM payguard.payment_events WHERE merchant_id = " + m)).isEqualTo("4"));
        assertThat(ClickHouseTestServer.query("SELECT sum(attempts) FROM payguard.merchant_minute_stats WHERE merchant_id = " + m))
                .isEqualTo("4");
    }

    // ---------------------------------------------------------------------------------------

    private static RowSink sink() {
        return new ClickHouseRowSink(clickHouse, Duration.ofSeconds(3));
    }

    private IngestLoop newLoop(String topic, IngestTopic mapping, String group, RowSink sink) {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, Containers.kafka().getBootstrapServers());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        KafkaConsumer<byte[], byte[]> consumer = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer());
        KafkaDeadLetters deadLetters = new KafkaDeadLetters(rawProducer, Duration.ofSeconds(10));
        IngestLoop loop = new IngestLoop(consumer, topic, mapping, new GenericAvro(REGISTRY)::decode, sink, deadLetters, IngestMetrics.NONE,
                new IngestLoop.Settings(10_000, Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofSeconds(1)), System::nanoTime);
        loops.add(loop);
        return loop;
    }

    private Thread run(IngestLoop loop) {
        Thread t = Thread.ofPlatform().name("ingest-test").start(() -> {
            try {
                loop.run();
            } catch (SimulatedCrash expected) {
                // the "process" died; its consumer was closed without committing
            }
        });
        threads.add(t);
        return t;
    }

    private static String newTopic(String base) {
        return newTopic(base, base + ".it-" + UUID.randomUUID());
    }

    private static String newTopic(String base, String name) {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", Containers.kafka().getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(name, 1, (short) 1))).all().get();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create topic " + name + " (" + base + ")", e);
        }
        return name;
    }

    private static void send(String topic, SpecificRecord... events) {
        for (SpecificRecord e : events) producer.send(new ProducerRecord<>(topic, UUID.randomUUID().toString(), e));
        producer.flush();
    }

    private static long committedOffset(String group, String topic) throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", Containers.kafka().getBootstrapServers()))) {
            var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get();
            var tp = new org.apache.kafka.common.TopicPartition(topic, 0);
            return offsets.containsKey(tp) && offsets.get(tp) != null ? offsets.get(tp).offset() : -1L;
        }
    }

    private static ConsumerRecord<byte[], byte[]> readOne(String topic) {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, Containers.kafka().getBootstrapServers());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "dlt-reader-" + UUID.randomUUID());
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (KafkaConsumer<byte[], byte[]> c = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
            c.subscribe(List.of(topic));
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (System.nanoTime() < deadline) {
                ConsumerRecords<byte[], byte[]> records = c.poll(Duration.ofMillis(500));
                if (!records.isEmpty()) return records.iterator().next();
            }
        }
        throw new AssertionError("Nothing on " + topic);
    }
}
