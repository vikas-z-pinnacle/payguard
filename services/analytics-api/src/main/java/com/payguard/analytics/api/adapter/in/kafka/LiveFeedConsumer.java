package com.payguard.analytics.api.adapter.in.kafka;

import com.payguard.analytics.api.application.LiveHub;
import com.payguard.analytics.core.FraudDecisionView;
import com.payguard.analytics.core.GenericAvro;
import com.payguard.analytics.core.InvalidEventException;
import com.payguard.analytics.core.PaymentEventView;
import com.payguard.analytics.core.Topics;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.apache.avro.generic.GenericRecord;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Broadcast consumer (ADR-0012): a unique group per pod, starting at the latest offset and never
 * committing, so every pod sees every payment and fraud event. At-most-once by design: on
 * reconnect the dashboard refills the last 5 minutes from the REST endpoints.
 */
public class LiveFeedConsumer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(LiveFeedConsumer.class);

    private final Supplier<Consumer<byte[], byte[]>> consumerFactory;
    private final GenericAvro avro;
    private final LiveHub hub;
    private volatile Consumer<byte[], byte[]> consumer;
    private volatile boolean running;
    private Thread thread;

    public LiveFeedConsumer(Supplier<Consumer<byte[], byte[]>> consumerFactory, GenericAvro avro, LiveHub hub) {
        this.consumerFactory = consumerFactory;
        this.avro = avro;
        this.hub = hub;
    }

    @Override
    public synchronized void start() {
        consumer = consumerFactory.get();
        running = true;
        thread = Thread.ofPlatform().name("live-feed").start(this::loop);
    }

    private void loop() {
        try {
            consumer.subscribe(List.of(Topics.PAYMENT_EVENTS, Topics.FRAUD_DECISIONS));
            while (running) {
                for (ConsumerRecord<byte[], byte[]> record : consumer.poll(Duration.ofMillis(200))) dispatch(record);
            }
        } catch (WakeupException e) {
            if (running) log.error("Live feed consumer woken unexpectedly", e);
        } catch (RuntimeException e) {
            log.error("Live feed consumer stopped", e);
        } finally {
            consumer.close(Duration.ofSeconds(2));
        }
    }

    private void dispatch(ConsumerRecord<byte[], byte[]> record) {
        try {
            GenericRecord event = avro.decode(record.topic(), record.value());
            if (event == null) return;
            if (Topics.PAYMENT_EVENTS.equals(record.topic())) PaymentEventView.from(event).ifPresent(hub::onPayment);
            else FraudDecisionView.from(event).ifPresent(hub::onFraudDecision);
        } catch (InvalidEventException e) {
            // The ingestor dead-letters bad records; the live view just skips them.
            log.debug("Skipping unreadable record {}-{}@{}: {}", record.topic(), record.partition(), record.offset(), e.getMessage());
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
