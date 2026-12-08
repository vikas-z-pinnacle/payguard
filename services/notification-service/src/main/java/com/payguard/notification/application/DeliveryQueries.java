package com.payguard.notification.application;

import com.payguard.notification.application.NotificationPorts.DeliveryStore;
import com.payguard.notification.application.NotificationPorts.DeliveryView;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/** Merchant-facing delivery log and resend (dashboard). Tenant-scoped by row-level security. */
public class DeliveryQueries {

    private final DeliveryStore store;
    private final TransactionTemplate tx;
    private final Clock clock;

    public DeliveryQueries(DeliveryStore store, TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.tx = tx;
        this.clock = clock;
    }

    /** Empty if the endpoint is not this merchant's. */
    public java.util.Optional<List<DeliveryView>> list(UUID merchantId, UUID endpointId, String status, UUID before, int limit) {
        return tx.execute(s -> {
            store.bindMerchant(merchantId);
            if (!store.endpointExists(merchantId, endpointId)) return java.util.Optional.<List<DeliveryView>>empty();
            return java.util.Optional.of(store.deliveries(merchantId, endpointId, status, before, limit));
        });
    }

    public boolean resend(UUID merchantId, UUID endpointId, UUID deliveryId) {
        Boolean ok = tx.execute(s -> {
            store.bindMerchant(merchantId);
            return store.resend(merchantId, endpointId, deliveryId, clock.instant());
        });
        return Boolean.TRUE.equals(ok);
    }
}
