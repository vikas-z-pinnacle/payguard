package com.payguard.analytics.ingest.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;

/** What the ingest loop needs from the outside world. */
public final class IngestPorts {

    private IngestPorts() {}

    /** Writes one block of rows to one table. Retrying with the same token must not duplicate rows. */
    public interface RowSink {
        void insert(String table, List<Map<String, Object>> rows, String deduplicationToken);
    }

    /** Synchronously forwards an unprocessable record, unchanged, to {@code <topic>.dlt}. */
    public interface DeadLetters {
        void send(ConsumerRecord<byte[], byte[]> record, String reason);
    }

    /** Avro bytes to a generic record (null for tombstones). */
    public interface Decoder {
        GenericRecord decode(String topic, byte[] value);
    }

    public interface IngestMetrics {
        void inserted(String topic, String table, int rows, Instant newestEventTime);

        void insertFailed(String topic);

        void deadLettered(String topic);

        IngestMetrics NONE = new IngestMetrics() {
            @Override public void inserted(String topic, String table, int rows, Instant newestEventTime) {}
            @Override public void insertFailed(String topic) {}
            @Override public void deadLettered(String topic) {}
        };
    }
}
