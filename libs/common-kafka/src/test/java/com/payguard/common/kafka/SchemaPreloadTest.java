package com.payguard.common.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.confluent.kafka.schemaregistry.client.MockSchemaRegistryClient;
import io.confluent.kafka.schemaregistry.client.SchemaRegistryClient;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.avro.Schema;
import org.apache.avro.specific.SpecificRecord;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

/**
 * Regression (ADR-0029): a payment-service pod started during a schema-registry outage reported ready and then
 * failed every payment, because outbox events are serialized inside the transaction and the serializer had no
 * cached schema ids. Preloading must make later writes independent of the registry, and readiness must wait for it.
 */
class SchemaPreloadTest {

    private static final String PAYMENTS = "payments.payment.events.v1";
    private static final String PAYOUTS = "payments.payout.events.v1";

    /**
     * A registry that can be switched off: remote calls (those declaring IOException, like the real client's HTTP
     * calls) then fail like an unreachable server. Local calls (configuration, providers) still work.
     */
    private static SchemaRegistryClient switchable(MockSchemaRegistryClient delegate, AtomicBoolean down) {
        return (SchemaRegistryClient) Proxy.newProxyInstance(SchemaRegistryClient.class.getClassLoader(),
                new Class<?>[] {SchemaRegistryClient.class}, (proxy, method, args) -> {
                    boolean remote = java.util.Arrays.asList(method.getExceptionTypes()).contains(IOException.class);
                    if (down.get() && remote) throw new IOException("registry unreachable");
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** A real event of every type the payment outbox writes, built like the sample but with other values. */
    private static List<SpecificRecord> realEvents(String topic) {
        return SchemaRegistration.CATALOG.get(topic).stream().map(AvroSamples::of).toList();
    }

    @Test
    void afterPreloadWritesNoLongerNeedTheRegistry() throws Exception {
        MockSchemaRegistryClient registry = new MockSchemaRegistryClient();
        SchemaRegistration.registerAll(registry);              // the CD pipeline registers schemas before deploying
        AtomicBoolean down = new AtomicBoolean(false);
        AvroPayloads payloads = new AvroPayloads(switchable(registry, down), false);

        payloads.preload(Set.of(PAYMENTS, PAYOUTS));
        down.set(true);

        for (String topic : List.of(PAYMENTS, PAYOUTS)) {
            for (SpecificRecord event : realEvents(topic)) {
                byte[] bytes = payloads.serialize(topic, event);
                assertThat(bytes[0]).isZero();                 // Confluent wire format: magic byte, then the schema id
                assertThat(bytes.length).isGreaterThan(5);
            }
        }
    }

    @Test
    void withoutPreloadTheFirstWriteFailsDuringAnOutage() throws Exception {
        MockSchemaRegistryClient registry = new MockSchemaRegistryClient();
        SchemaRegistration.registerAll(registry);
        AvroPayloads payloads = new AvroPayloads(switchable(registry, new AtomicBoolean(true)), false);

        SpecificRecord event = realEvents(PAYMENTS).get(0);
        assertThatThrownBy(() -> payloads.serialize(PAYMENTS, event)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void readinessStaysDownUntilTheRegistryIsReachableThenStaysUp() throws Exception {
        MockSchemaRegistryClient registry = new MockSchemaRegistryClient();
        SchemaRegistration.registerAll(registry);
        AtomicBoolean down = new AtomicBoolean(true);
        OutboxWriter writer = new OutboxWriter(null, new AvroPayloads(switchable(registry, down), false),
                java.util.Map.of("payment", PAYMENTS, "payout", PAYOUTS), java.time.Clock.systemUTC());
        OutboxSchemaReadiness readiness = new OutboxSchemaReadiness(writer, Duration.ofMillis(50));
        readiness.afterPropertiesSet();
        try {
            Thread.sleep(300);
            assertThat(readiness.health().getStatus()).isEqualTo(Status.DOWN);
            assertThat(readiness.health().getDetails().get("reason").toString()).contains("registry unreachable");

            down.set(false);
            awaitLoaded(readiness);
            assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);

            down.set(true);                                    // a later outage doesn't make the pod unready
            Thread.sleep(200);
            assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);
        } finally {
            readiness.destroy();
        }
    }

    @Test
    void preloadFailsWhenASchemaWasNeverRegistered() {
        AvroPayloads payloads = new AvroPayloads(new MockSchemaRegistryClient(), false);   // empty registry
        assertThatThrownBy(() -> payloads.preload(Set.of(PAYMENTS))).isInstanceOf(RuntimeException.class);
    }

    @Test
    void samplesCoverEveryCatalogSchema() {
        for (List<Schema> schemas : SchemaRegistration.CATALOG.values()) {
            for (Schema schema : schemas) {
                SpecificRecord sample = AvroSamples.of(schema);
                assertThat(sample.getSchema()).isEqualTo(schema);
            }
        }
        // Spot-check logical types: they must be the Java types the generated classes use.
        SpecificRecord captured = AvroSamples.of(com.payguard.events.payments.PaymentCaptured.getClassSchema());
        Object envelope = captured.get(captured.getSchema().getField("envelope").pos());
        SpecificRecord env = (SpecificRecord) envelope;
        assertThat(env.get(env.getSchema().getField("event_id").pos())).isInstanceOf(UUID.class);
        assertThat(env.get(env.getSchema().getField("occurred_at").pos())).isInstanceOf(Instant.class);
    }

    private static void awaitLoaded(OutboxSchemaReadiness readiness) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!readiness.loaded() && System.currentTimeMillis() < deadline) Thread.sleep(20);
    }
}
