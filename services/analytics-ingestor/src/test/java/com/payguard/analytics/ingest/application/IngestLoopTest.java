package com.payguard.analytics.ingest.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.payguard.analytics.core.InvalidEventException;
import com.payguard.analytics.ingest.application.IngestPorts.IngestMetrics;
import com.payguard.analytics.ingest.domain.IngestTopic;
import com.payguard.events.payments.PaymentAuthorized;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.AnalyticsEvents.Pay;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The block/intent protocol against Kafka's MockConsumer. Records carry a marker in their value;
 * the fake decoder turns markers into authorised-payment events (or rejects "poison").
 */
class IngestLoopTest {

    private static final String TOPIC = "payments.payment.events.v1";
    private static final TopicPartition TP = new TopicPartition(TOPIC, 0);
    private static final UUID MERCHANT = UUID.randomUUID();

    private final AtomicLong clock = new AtomicLong();
    private final List<Insert> inserts = new ArrayList<>();
    private final List<String> deadLettered = new ArrayList<>();
    private final Map<Long, OffsetAndMetadata> committedDuringInsert = new HashMap<>();
    private MockConsumer<byte[], byte[]> consumer;
    private int failNextInserts;

    private record Insert(String table, int rows, String token) {}

    @BeforeEach
    void setUp() {
        consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
    }

    private IngestLoop loop(int maxRows) {
        return loop(maxRows, null);
    }

    /** @param previousCommit what an earlier owner of the partition committed (null = nothing) */
    private IngestLoop loop(int maxRows, OffsetAndMetadata previousCommit) {
        IngestLoop loop = new IngestLoop(consumer, TOPIC, IngestTopic.PAYMENTS,
                (topic, value) -> {
                    String marker = new String(value, StandardCharsets.UTF_8);
                    if (marker.equals("poison")) throw new InvalidEventException("unreadable");
                    PaymentAuthorized e = AnalyticsEvents.authorized(Pay.of(MERCHANT, 1_000, Instant.parse("2026-03-10T10:00:00Z")));
                    return e;
                },
                (table, rows, token) -> {
                    committedDuringInsert.put((long) inserts.size(), consumer.committed(Set.of(TP)).get(TP));
                    if (failNextInserts > 0) {
                        failNextInserts--;
                        throw new IllegalStateException("ClickHouse unavailable");
                    }
                    inserts.add(new Insert(table, rows.size(), token));
                },
                (record, reason) -> deadLettered.add(record.offset() + ":" + reason),
                IngestMetrics.NONE,
                new IngestLoop.Settings(maxRows, Duration.ofSeconds(2), Duration.ZERO, Duration.ofSeconds(1)),
                clock::get);
        loop.subscribe();
        consumer.updateBeginningOffsets(Map.of(TP, 0L));
        consumer.rebalance(List.of(TP));
        if (previousCommit != null) consumer.commitSync(Map.of(TP, previousCommit));
        loop.rebalanceListener().onPartitionsAssigned(List.of(TP));
        return loop;
    }

    private void add(long offset, String marker) {
        consumer.addRecord(new ConsumerRecord<>(TOPIC, 0, offset, null, marker.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void cutsBlocksBySizeAndCommitsAfterTheInsert() {
        IngestLoop loop = loop(3);
        for (long i = 0; i < 7; i++) add(i, "ok");
        loop.step();

        // Two full blocks; the 7th record waits for more records or for its age to pass 2 s.
        assertThat(inserts).extracting(Insert::token).containsExactly(TOPIC + "-0-0-2", TOPIC + "-0-3-5");
        assertThat(consumer.committed(Set.of(TP)).get(TP).offset()).isEqualTo(6);

        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        loop.step();
        assertThat(inserts).extracting(Insert::token).endsWith(TOPIC + "-0-6-6");
        assertThat(consumer.committed(Set.of(TP)).get(TP)).isEqualTo(new OffsetAndMetadata(7));
    }

    @Test
    void recordsTheIntentBeforeInserting() {
        IngestLoop loop = loop(2);
        add(0, "ok");
        add(1, "ok");
        loop.step();

        OffsetAndMetadata during = committedDuringInsert.get(0L);
        assertThat(during.offset()).isEqualTo(0);
        assertThat(during.metadata()).isEqualTo(IngestLoop.INTENT_PREFIX + "1");
        assertThat(consumer.committed(Set.of(TP)).get(TP).metadata()).isEmpty();
    }

    @Test
    void failedInsertPausesThePartitionAndRetriesTheSameBlock() {
        IngestLoop loop = loop(2);
        add(0, "ok");
        add(1, "ok");
        failNextInserts = 2;

        loop.step();
        assertThat(inserts).isEmpty();
        assertThat(consumer.paused()).containsExactly(TP);

        add(2, "ok");
        add(3, "ok");
        loop.step(); // still inside the back-off window: no retry yet
        assertThat(inserts).isEmpty();

        clock.addAndGet(Duration.ofMillis(300).toNanos());
        loop.step(); // second failure
        clock.addAndGet(Duration.ofSeconds(1).toNanos());
        loop.step(); // succeeds with the original boundaries, then the next block follows

        assertThat(inserts).extracting(Insert::token).startsWith(TOPIC + "-0-0-1");
        assertThat(consumer.paused()).isEmpty();
    }

    @Test
    void poisonRecordsGoToTheDltAndDoNotBlockTheRest() {
        IngestLoop loop = loop(3);
        add(0, "ok");
        add(1, "poison");
        add(2, "ok");
        loop.step();

        assertThat(deadLettered).containsExactly("1:unreadable");
        assertThat(inserts).containsExactly(new Insert("payment_events", 2, TOPIC + "-0-0-2"));
        assertThat(consumer.committed(Set.of(TP)).get(TP).offset()).isEqualTo(3);
    }

    @Test
    void resumesAnInterruptedBlockWithItsOriginalBoundaries() {
        // A previous owner recorded intent for 0..1, inserted, and died before the final commit.
        IngestLoop loop = loop(10, new OffsetAndMetadata(0, IngestLoop.INTENT_PREFIX + "1"));
        for (long i = 0; i < 5; i++) add(i, "ok");
        loop.step();

        // Without the intent this would be one block 0..4 with a new token, duplicating 0..1.
        assertThat(inserts.getFirst()).isEqualTo(new Insert("payment_events", 2, TOPIC + "-0-0-1"));
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        loop.step();
        assertThat(inserts).extracting(Insert::token).containsExactly(TOPIC + "-0-0-1", TOPIC + "-0-2-4");
    }
}
