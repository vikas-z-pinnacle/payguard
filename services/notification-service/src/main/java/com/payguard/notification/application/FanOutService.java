package com.payguard.notification.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.notification.application.NotificationPorts.DeliveryStore;
import com.payguard.notification.application.NotificationPorts.Endpoint;
import com.payguard.notification.domain.WebhookEvents;
import com.payguard.notification.domain.WebhookEvents.WebhookEvent;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Event → stored webhook body → one delivery per subscribed endpoint, in one transaction per
 * Kafka batch. Replays are no-ops: the body is keyed by event id and each delivery id is derived
 * from (event, endpoint).
 */
public class FanOutService {

    private final DeliveryStore store;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final boolean livemode;
    private final ObjectMapper json = new ObjectMapper();

    public FanOutService(DeliveryStore store, TransactionTemplate tx, Clock clock, boolean livemode) {
        this.store = store;
        this.tx = tx;
        this.clock = clock;
        this.livemode = livemode;
    }

    /** @return deliveries scheduled (including ones that already existed) */
    public int onEvents(List<Object> events) {
        List<WebhookEvent> rendered = new ArrayList<>();
        for (Object e : events) WebhookEvents.render(e, livemode).ifPresent(rendered::add);
        if (rendered.isEmpty()) return 0;
        Integer scheduled = tx.execute(s -> {
            store.bindSystem();
            int n = 0;
            for (WebhookEvent w : rendered) {
                List<Endpoint> endpoints = store.subscribedEndpoints(w.merchantId(), w.type());
                if (endpoints.isEmpty()) continue; // nothing to deliver; don't store bodies nobody receives
                store.insertEvent(w, toJson(w));
                for (Endpoint ep : endpoints) {
                    store.insertDelivery(w.eventId(), ep.endpointId(), w.merchantId(), clock.instant());
                    n++;
                }
            }
            return n;
        });
        return scheduled == null ? 0 : scheduled;
    }

    public void onEndpointState(Endpoint endpoint) {
        tx.executeWithoutResult(s -> {
            store.bindSystem();
            store.upsertEndpoint(endpoint);
        });
    }

    public void onEndpointDeleted(UUID endpointId) {
        tx.executeWithoutResult(s -> {
            store.bindSystem();
            store.deleteEndpoint(endpointId);
        });
    }

    private String toJson(WebhookEvent w) {
        try {
            return json.writeValueAsString(w.body());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unserialisable webhook body", e);
        }
    }
}
