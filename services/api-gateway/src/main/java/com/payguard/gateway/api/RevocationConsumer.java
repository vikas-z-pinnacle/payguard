package com.payguard.gateway.api;

import com.payguard.events.merchants.MerchantState;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Broadcast consumer of merchants.merchant.state.v1 (unique group per pod, from "latest"): drops
 * cached credentials of revoked keys and of merchants whose state changed, within seconds instead
 * of the 5-minute cache TTL (ADR-0013 §2).
 */
public class RevocationConsumer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RevocationConsumer.class);

    private final String bootstrapServers;
    private final String schemaRegistryUrl;
    private final String topic;
    private final CredentialStore credentials;
    private volatile KafkaConsumer<String, Object> consumer;
    private volatile boolean running;
    private Thread thread;

    public RevocationConsumer(String bootstrapServers, String schemaRegistryUrl, String topic, CredentialStore credentials) {
        this.bootstrapServers = bootstrapServers;
        this.schemaRegistryUrl = schemaRegistryUrl;
        this.topic = topic;
        this.credentials = credentials;
    }

    @Override
    public synchronized void start() {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "api-gateway-revocations-" + UUID.randomUUID());
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put("schema.registry.url", schemaRegistryUrl);
        config.put("specific.avro.reader", true);
        config.put("avro.use.logical.type.converters", true);
        KafkaAvroDeserializer values = new KafkaAvroDeserializer();
        values.configure(config, false);
        consumer = new KafkaConsumer<>(config, new StringDeserializer(), values);
        running = true;
        thread = Thread.ofPlatform().name("revocations").start(this::loop);
    }

    private void loop() {
        try {
            consumer.subscribe(List.of(topic));
            while (running) {
                for (ConsumerRecord<String, Object> r : consumer.poll(Duration.ofMillis(500))) {
                    if (r.value() instanceof MerchantState s) {
                        credentials.invalidate(s.getMerchantId(), List.copyOf(s.getRevokedApiKeyIds()));
                    }
                }
            }
        } catch (WakeupException e) {
            if (running) log.error("Revocation consumer woken unexpectedly", e);
        } catch (RuntimeException e) {
            // Cached credentials still expire after 5 minutes; alert on this log line.
            log.error("Revocation consumer stopped", e);
        } finally {
            consumer.close(Duration.ofSeconds(2));
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (consumer != null) consumer.wakeup();
        if (thread != null) {
            try {
                thread.join(Duration.ofSeconds(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
