package com.payguard.analytics.ingest.application;

import com.payguard.analytics.core.InvalidEventException;
import com.payguard.analytics.ingest.application.IngestPorts.Decoder;
import com.payguard.analytics.ingest.application.IngestPorts.DeadLetters;
import com.payguard.analytics.ingest.application.IngestPorts.IngestMetrics;
import com.payguard.analytics.ingest.application.IngestPorts.RowSink;
import com.payguard.analytics.ingest.domain.IngestTopic;
import com.payguard.analytics.ingest.domain.IngestTopic.Row;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One consumer thread: Kafka partition → ClickHouse blocks, exactly once in effect (ADR-0025).
 *
 * <ol>
 *   <li>Records are buffered per partition. A block is cut at {@code maxBlockRows} or when the
 *       oldest buffered record is {@code maxBlockWait} old.</li>
 *   <li>Before inserting, the block's range is recorded as an <b>intent</b>: the partition's
 *       committed offset stays at the block start, with metadata {@code pg-pending:<last>}.</li>
 *   <li>Every table insert carries {@code insert_deduplication_token = topic-partition-first-last}.</li>
 *   <li>Then the offset after the block is committed.</li>
 * </ol>
 * If the process dies between 2 and 4, the next owner of the partition reads the intent and
 * rebuilds exactly the same block (same records, same token), so ClickHouse skips what was
 * already written, rollups included. Token-only deduplication isn't enough by itself: a
 * re-polled batch usually has different boundaries, and therefore a different token.
 *
 * <p>Failures: unreadable or invalid records go to the DLT; insert failures pause the partition
 * and retry the same block with exponential back-off (back-pressure, never data loss).
 */
public final class IngestLoop implements Runnable {

    static final String INTENT_PREFIX = "pg-pending:";
    private static final Logger log = LoggerFactory.getLogger(IngestLoop.class);

    public record Settings(int maxBlockRows, Duration maxBlockWait, Duration pollTimeout, Duration maxBackoff) {
        public Settings {
            if (maxBlockRows <= 0) throw new IllegalArgumentException("maxBlockRows must be positive");
        }
    }

    private final Consumer<byte[], byte[]> consumer;
    private final String topicName;
    private final IngestTopic topic;
    private final Decoder decoder;
    private final RowSink sink;
    private final DeadLetters deadLetters;
    private final IngestMetrics metrics;
    private final Settings settings;
    private final LongSupplier nanoTime;
    private final Map<TopicPartition, PartitionState> partitions = new HashMap<>();
    private volatile boolean running = true;
    private volatile long lastProgressNanos;

    public IngestLoop(Consumer<byte[], byte[]> consumer, String topicName, IngestTopic topic, Decoder decoder, RowSink sink,
                      DeadLetters deadLetters, IngestMetrics metrics, Settings settings, LongSupplier nanoTime) {
        this.consumer = consumer;
        this.topicName = topicName;
        this.topic = topic;
        this.decoder = decoder;
        this.sink = sink;
        this.deadLetters = deadLetters;
        this.metrics = metrics;
        this.settings = settings;
        this.nanoTime = nanoTime;
        this.lastProgressNanos = nanoTime.getAsLong();
    }

    @Override
    public void run() {
        subscribe();
        try {
            while (running) step();
        } catch (WakeupException e) {
            if (running) throw e;
        } finally {
            // No commit on close: anything not committed is re-read (and deduplicated) by the next owner.
            consumer.close(Duration.ofSeconds(5));
        }
    }

    /** Stops after the current step; safe from any thread. */
    public void stop() {
        running = false;
        consumer.wakeup();
    }

    /** For health checks: last time a poll completed. */
    public long lastProgressNanos() {
        return lastProgressNanos;
    }

    private final ConsumerRebalanceListener rebalanceListener = new ConsumerRebalanceListener() {
            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> revoked) {
                // Uncommitted work is dropped; the new owner resumes from the commit (and intent).
                revoked.forEach(partitions::remove);
            }

            @Override
            public void onPartitionsLost(Collection<TopicPartition> lost) {
                lost.forEach(partitions::remove);
            }

            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> assigned) {
                if (assigned.isEmpty()) return;
                Map<TopicPartition, OffsetAndMetadata> committed = consumer.committed(new HashSet<>(assigned));
                for (TopicPartition tp : assigned) {
                    PartitionState state = new PartitionState();
                    OffsetAndMetadata c = committed.get(tp);
                    if (c != null && c.metadata() != null && c.metadata().startsWith(INTENT_PREFIX)) {
                        state.pinnedEnd = Long.parseLong(c.metadata().substring(INTENT_PREFIX.length()));
                        log.info("Resuming {} from intent: block {}..{} is rebuilt with its original token", tp, c.offset(), state.pinnedEnd);
                    }
                    partitions.put(tp, state);
                }
                consumer.resume(assigned);
            }
        };

    void subscribe() {
        consumer.subscribe(List.of(topicName), rebalanceListener);
    }

    /** For tests: MockConsumer.rebalance() does not invoke listeners. */
    ConsumerRebalanceListener rebalanceListener() {
        return rebalanceListener;
    }

    void step() {
        ConsumerRecords<byte[], byte[]> records = consumer.poll(settings.pollTimeout());
        long now = nanoTime.getAsLong();
        lastProgressNanos = now;
        for (ConsumerRecord<byte[], byte[]> record : records) {
            TopicPartition tp = new TopicPartition(record.topic(), record.partition());
            PartitionState state = partitions.computeIfAbsent(tp, k -> new PartitionState());
            if (state.buffer.isEmpty()) state.oldestArrivalNanos = now;
            state.buffer.add(record);
        }
        for (Map.Entry<TopicPartition, PartitionState> entry : new ArrayList<>(partitions.entrySet())) {
            // Several blocks may be ready at once (a large poll, or a resumed partition).
            while (partitions.get(entry.getKey()) == entry.getValue() && flushIfReady(entry.getKey(), entry.getValue(), now)) {
                // keep cutting blocks
            }
            boundBuffer(entry.getKey(), entry.getValue());
        }
    }

    /** @return true if a block was written and committed */
    private boolean flushIfReady(TopicPartition tp, PartitionState state, long now) {
        if (now < state.retryAtNanos) return false;
        if (state.inFlight == null) {
            List<ConsumerRecord<byte[], byte[]>> candidate = nextBlock(tp, state, now);
            if (candidate.isEmpty()) return false;
            try {
                state.inFlight = build(candidate);
            } catch (RuntimeException e) {
                fail(tp, state, now, "dead-letter publish failed", e);
                return false;
            }
            for (int i = 0; i < candidate.size(); i++) state.buffer.removeFirst();
        }
        Block block = state.inFlight;
        try {
            if (!block.intentWritten) {
                consumer.commitSync(Map.of(tp, new OffsetAndMetadata(block.first, INTENT_PREFIX + block.last)));
                block.intentWritten = true;
            }
            for (Map.Entry<String, List<Map<String, Object>>> table : block.rowsByTable.entrySet()) {
                sink.insert(table.getKey(), table.getValue(), block.token);
                metrics.inserted(topicName, table.getKey(), table.getValue().size(), block.newestEventTime);
            }
            consumer.commitSync(Map.of(tp, new OffsetAndMetadata(block.last + 1)));
        } catch (WakeupException e) {
            throw e;
        } catch (RuntimeException e) {
            if (block.intentWritten) state.pinnedEnd = block.last;
            fail(tp, state, now, "insert or commit failed", e);
            return false;
        }
        state.inFlight = null;
        state.pinnedEnd = null;
        state.failures = 0;
        state.retryAtNanos = 0;
        if (consumer.paused().contains(tp)) consumer.resume(List.of(tp));
        return true;
    }

    /** The records of the next block, or empty if no block is ready yet. */
    private List<ConsumerRecord<byte[], byte[]>> nextBlock(TopicPartition tp, PartitionState state, long now) {
        List<ConsumerRecord<byte[], byte[]>> out = new ArrayList<>();
        if (state.pinnedEnd != null) {
            // Rebuild the interrupted block exactly: wait until everything up to its end is fetched.
            if (consumer.position(tp) <= state.pinnedEnd) return out;
            for (ConsumerRecord<byte[], byte[]> r : state.buffer) {
                if (r.offset() > state.pinnedEnd) break;
                out.add(r);
            }
            if (out.isEmpty()) state.pinnedEnd = null; // its records are gone (retention); nothing to rebuild
            return out;
        }
        if (state.buffer.isEmpty()) return out;
        boolean full = state.buffer.size() >= settings.maxBlockRows();
        boolean old = now - state.oldestArrivalNanos >= settings.maxBlockWait().toNanos();
        if (!full && !old) return out;
        for (ConsumerRecord<byte[], byte[]> r : state.buffer) {
            if (out.size() == settings.maxBlockRows()) break;
            out.add(r);
        }
        return out;
    }

    private Block build(List<ConsumerRecord<byte[], byte[]>> records) {
        Map<String, List<Map<String, Object>>> byTable = new LinkedHashMap<>();
        Instant newest = Instant.EPOCH;
        for (ConsumerRecord<byte[], byte[]> record : records) {
            List<Row> rows;
            try {
                GenericRecord event = decoder.decode(record.topic(), record.value());
                rows = event == null ? List.of() : topic.rows(event);
            } catch (InvalidEventException e) {
                log.warn("Dead-lettering {}-{}@{}: {}", record.topic(), record.partition(), record.offset(), e.getMessage());
                deadLetters.send(record, e.getMessage());
                metrics.deadLettered(topicName);
                continue;
            }
            for (Row row : rows) {
                byTable.computeIfAbsent(row.table(), t -> new ArrayList<>()).add(row.values());
                if (row.eventTime().isAfter(newest)) newest = row.eventTime();
            }
        }
        ConsumerRecord<byte[], byte[]> first = records.getFirst();
        long last = records.getLast().offset();
        String token = first.topic() + "-" + first.partition() + "-" + first.offset() + "-" + last;
        return new Block(first.offset(), last, token, byTable, newest);
    }

    private void fail(TopicPartition tp, PartitionState state, long now, String what, RuntimeException e) {
        state.failures++;
        long backoff = Math.min(settings.maxBackoff().toNanos(), Duration.ofMillis(250).toNanos() << Math.min(state.failures - 1, 16));
        state.retryAtNanos = now + backoff;
        if (partitions.containsKey(tp) && !consumer.paused().contains(tp)) consumer.pause(List.of(tp));
        metrics.insertFailed(topicName);
        log.warn("{} on {} (attempt {}), retrying in {} ms: {}", what, tp, state.failures, backoff / 1_000_000, e.toString());
    }

    /** Pause fetching when a partition's buffer is large, except while rebuilding a pinned block. */
    private void boundBuffer(TopicPartition tp, PartitionState state) {
        if (!partitions.containsKey(tp) || state.failures > 0) return;
        boolean paused = consumer.paused().contains(tp);
        boolean large = state.buffer.size() >= settings.maxBlockRows() * 4;
        if (large && !paused && state.pinnedEnd == null) consumer.pause(List.of(tp));
        else if (!large && paused) consumer.resume(List.of(tp));
    }

    private static final class PartitionState {
        final ArrayDeque<ConsumerRecord<byte[], byte[]>> buffer = new ArrayDeque<>();
        long oldestArrivalNanos;
        Long pinnedEnd;
        Block inFlight;
        int failures;
        long retryAtNanos;
    }

    private static final class Block {
        final long first;
        final long last;
        final String token;
        final Map<String, List<Map<String, Object>>> rowsByTable;
        final Instant newestEventTime;
        boolean intentWritten;

        Block(long first, long last, String token, Map<String, List<Map<String, Object>>> rowsByTable, Instant newestEventTime) {
            this.first = first;
            this.last = last;
            this.token = token;
            this.rowsByTable = rowsByTable;
            this.newestEventTime = newestEventTime;
        }
    }

    /** Partitions currently owned (for tests and health). */
    Set<TopicPartition> ownedPartitions() {
        return Set.copyOf(partitions.keySet());
    }
}
