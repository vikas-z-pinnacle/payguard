package com.payguard.analytics.core;

import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import java.util.HashMap;
import java.util.Map;
import org.apache.avro.generic.GenericRecord;

/**
 * Deserialises Confluent-framed Avro into {@link GenericRecord}s. The analytics services keep raw
 * bytes from Kafka and decode them here, so an undecodable record can be forwarded unchanged to
 * the dead-letter topic.
 */
public final class GenericAvro implements AutoCloseable {

    private final KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer();

    public GenericAvro(String schemaRegistryUrl) {
        Map<String, Object> config = new HashMap<>();
        config.put("schema.registry.url", schemaRegistryUrl);
        config.put("specific.avro.reader", false);
        config.put("avro.use.logical.type.converters", true);
        deserializer.configure(config, false);
    }

    /**
     * @return the record, or null for a tombstone
     * @throws InvalidEventException when the bytes are not a readable Avro record
     */
    public GenericRecord decode(String topic, byte[] value) {
        if (value == null) return null;
        try {
            Object decoded = deserializer.deserialize(topic, value);
            if (decoded instanceof GenericRecord record) return record;
            throw new InvalidEventException("Not an Avro record: " + (decoded == null ? "null" : decoded.getClass().getName()));
        } catch (InvalidEventException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new InvalidEventException("Undecodable Avro payload: " + e.getMessage());
        }
    }

    @Override
    public void close() {
        deserializer.close();
    }
}
