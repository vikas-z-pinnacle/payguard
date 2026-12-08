package com.payguard.notification.adapter.in.kafka;

import com.payguard.events.merchants.WebhookEndpointState;
import com.payguard.notification.application.FanOutService;
import com.payguard.notification.application.NotificationPorts.Endpoint;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.support.serializer.SerializationUtils;

/** Endpoint projection (compacted topic) and payment/payout events (fan-out). */
public class NotificationKafkaListeners {

    private final FanOutService fanOut;

    public NotificationKafkaListeners(FanOutService fanOut) {
        this.fanOut = fanOut;
    }

    @KafkaListener(id = "notification-endpoint-state", topics = "merchants.webhook-endpoint.state.v1",
            groupId = "notification-service-endpoints")
    public void onEndpointState(ConsumerRecord<String, Object> record) {
        if (record.value() instanceof WebhookEndpointState s) {
            fanOut.onEndpointState(new Endpoint(s.getEndpointId(), s.getMerchantId(), s.getUrl(), List.copyOf(s.getEnabledEvents()),
                    s.getStatus().name(), s.getSecretVersion(), s.getEnvelope().getAggregateVersion()));
        } else if (record.value() == null && record.headers().lastHeader(SerializationUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER) == null
                && record.key() != null) {
            fanOut.onEndpointDeleted(UUID.fromString(record.key())); // tombstone
        } else if (record.value() == null) {
            throw new IllegalStateException("Undeserialisable endpoint state at offset " + record.offset());
        }
    }

    @KafkaListener(id = "notification-events", topics = {"payments.payment.events.v1", "payments.payout.events.v1"},
            groupId = "notification-service", batch = "true")
    public void onEvents(List<ConsumerRecord<String, Object>> records) {
        List<Object> values = new ArrayList<>(records.size());
        for (ConsumerRecord<String, Object> r : records) {
            // Poison records arrive as null values in batch listeners: fail them so they reach the DLT (ADR-0006).
            if (r.value() == null && r.headers().lastHeader(SerializationUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER) != null) {
                throw new BatchListenerFailedException("Undeserialisable record", r);
            }
            if (r.value() != null) values.add(r.value());
        }
        fanOut.onEvents(values);
    }
}
