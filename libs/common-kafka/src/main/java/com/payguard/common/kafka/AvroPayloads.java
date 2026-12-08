package com.payguard.common.kafka;

import io.confluent.kafka.schemaregistry.client.SchemaRegistryClient;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.avro.Schema;
import org.apache.avro.specific.SpecificRecord;

/**
 * Serialises events to Confluent wire format (magic byte + schema id + Avro body), exactly the
 * bytes a KafkaAvroSerializer would put on the topic. The outbox stores these bytes; Debezium
 * passes them through unchanged (ADR-0005), so consumers see ordinary Avro messages.
 * Subject strategy: TopicRecordNameStrategy (several event types per topic, ADR-0007).
 *
 * <p>The serializer looks schema ids up in the registry on first use and caches them. Outbox writes happen inside
 * the business transaction, so an uncached lookup during a registry outage fails the payment itself.
 * {@link #preload} fills the cache at startup; services report ready only after it succeeded (ADR-0029).
 */
public class AvroPayloads {

    private final KafkaAvroSerializer serializer;

    public AvroPayloads(String schemaRegistryUrl, boolean autoRegisterSchemas) {
        this.serializer = new KafkaAvroSerializer();   // builds its own client from the URL (mock:// in tests)
        serializer.configure(config(schemaRegistryUrl, autoRegisterSchemas), false);
    }

    /** With a given registry client (tests). */
    AvroPayloads(SchemaRegistryClient client, boolean autoRegisterSchemas) {
        this.serializer = new KafkaAvroSerializer(client);
        serializer.configure(config("http://unused", autoRegisterSchemas), false);
    }

    private static Map<String, Object> config(String schemaRegistryUrl, boolean autoRegisterSchemas) {
        Map<String, Object> config = new HashMap<>();
        config.put("schema.registry.url", schemaRegistryUrl);
        config.put("auto.register.schemas", autoRegisterSchemas);
        config.put("use.latest.version", !autoRegisterSchemas);
        config.put("value.subject.name.strategy", "io.confluent.kafka.serializers.subject.TopicRecordNameStrategy");
        // Generated classes use UUID/Instant for uuid/timestamp-micros; without this flag the
        // Confluent (de)serializers ignore Avro logical types and consumers fail on them.
        config.put("avro.use.logical.type.converters", true);
        return config;
    }

    public byte[] serialize(String topic, SpecificRecord event) {
        return serializer.serialize(topic, event);
    }

    /**
     * Resolves the schema id of every event type published to these topics (from the catalog), so later writes
     * don't need the registry. Throws if the registry can't be reached or a schema isn't registered.
     */
    public void preload(Collection<String> topics) {
        for (String topic : topics) {
            List<Schema> schemas = SchemaRegistration.CATALOG.get(topic);
            if (schemas == null) throw new IllegalArgumentException("Topic not in the event catalog: " + topic);
            for (Schema schema : schemas) {
                serializer.serialize(topic, AvroSamples.of(schema));
            }
        }
    }
}
