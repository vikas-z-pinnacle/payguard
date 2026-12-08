package com.payguard.common.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.common.db.UuidV7;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.specific.SpecificRecord;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Appends an event to the service's outbox table IN THE CALLER'S TRANSACTION (ADR-0005).
 * The state change and its event commit together or not at all: no dual write.
 */
public class OutboxWriter {

    private final JdbcClient jdbc;
    private final AvroPayloads payloads;
    private final Map<String, String> topicByAggregateType;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();

    public OutboxWriter(JdbcClient jdbc, AvroPayloads payloads, Map<String, String> topicByAggregateType, Clock clock) {
        this.jdbc = jdbc;
        this.payloads = payloads;
        this.topicByAggregateType = Map.copyOf(topicByAggregateType);
        this.clock = clock;
    }

    /** Caches the schema ids of every event this writer can append (see {@link AvroPayloads#preload}). */
    public void preloadSchemas() {
        payloads.preload(new java.util.TreeSet<>(topicByAggregateType.values()));
    }

    public UUID append(String aggregateType, UUID aggregateId, UUID merchantId, SpecificRecord event) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox writes must join the business transaction");
        }
        String topic = topicByAggregateType.get(aggregateType);
        if (topic == null) throw new IllegalArgumentException("No topic for aggregate type " + aggregateType);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("merchant_id", merchantId.toString());
        String requestId = MDC.get("request_id");
        if (requestId != null) headers.put("correlation_id", requestId);
        String traceparent = MDC.get("traceparent");
        if (traceparent != null) headers.put("traceparent", traceparent);

        UUID id = UuidV7.generate(clock);
        jdbc.sql("""
                INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, headers)
                VALUES (:id, :type, :aggregateId, :eventType, :payload, CAST(:headers AS jsonb))""")
                .param("id", id)
                .param("type", aggregateType)
                .param("aggregateId", aggregateId)
                .param("eventType", event.getSchema().getName())
                .param("payload", payloads.serialize(topic, event))
                .param("headers", toJson(headers))
                .update();
        return id;
    }

    /**
     * A tombstone (null payload) for a compacted topic: once compacted, the key disappears.
     * The Debezium outbox router turns an empty payload into a Kafka tombstone.
     */
    public UUID appendTombstone(String aggregateType, UUID aggregateId, UUID merchantId, String eventType) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox writes must join the business transaction");
        }
        if (!topicByAggregateType.containsKey(aggregateType)) throw new IllegalArgumentException("No topic for aggregate type " + aggregateType);
        UUID id = UuidV7.generate(clock);
        jdbc.sql("""
                INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, headers)
                VALUES (:id, :type, :aggregateId, :eventType, NULL, CAST(:headers AS jsonb))""")
                .param("id", id)
                .param("type", aggregateType)
                .param("aggregateId", aggregateId)
                .param("eventType", eventType)
                .param("headers", toJson(Map.of("merchant_id", merchantId.toString())))
                .update();
        return id;
    }

    private String toJson(Map<String, String> headers) {
        try {
            return json.writeValueAsString(headers);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
