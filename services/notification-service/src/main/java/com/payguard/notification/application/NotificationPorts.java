package com.payguard.notification.application;

import com.payguard.notification.domain.WebhookEvents.WebhookEvent;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class NotificationPorts {

    private NotificationPorts() {}

    public record Endpoint(UUID endpointId, UUID merchantId, String url, List<String> enabledEvents, String status, int secretVersion,
                           long version) {}

    /** A delivery claimed for sending, with everything needed to send it. */
    public record Claimed(UUID deliveryId, UUID eventId, UUID endpointId, UUID merchantId, String eventType, int attempt, Instant eventCreatedAt,
                          String url, int secretVersion, byte[] body) {}

    /** Webhook backlog for storm detection; each count saturates at {@code cap}. */
    public record Backlog(long due, long queued, long openCircuits) {}

    public record Outcome(Integer httpStatus, String errorCode, int durationMs, String responseExcerpt) {}

    public record DeliveryView(UUID deliveryId, UUID eventId, String eventType, String status, int attemptCount, Instant nextAttemptAt,
                               Integer lastHttpStatus, String lastErrorCode, Instant createdAt) {}

    /**
     * Persistence. Methods run in the caller's transaction after {@link #bindSystem()} or
     * {@link #bindMerchant(UUID)} (row-level security).
     */
    public interface DeliveryStore {
        void bindSystem();

        /** Deliveries due now, all queued (pending or retrying), and endpoints with an open circuit; counts capped. */
        Backlog backlog(Instant now, int cap);

        void bindMerchant(UUID merchantId);

        /** Applies the endpoint state if newer than what we have. */
        void upsertEndpoint(Endpoint endpoint);

        /** Tombstone: endpoint gone; its pending deliveries are canceled. */
        void deleteEndpoint(UUID endpointId);

        List<Endpoint> subscribedEndpoints(UUID merchantId, String eventType);

        boolean endpointExists(UUID merchantId, UUID endpointId);

        void insertEvent(WebhookEvent event, String payloadJson);

        /** Idempotent: one delivery per (event, endpoint), id derived from both. */
        void insertDelivery(UUID eventId, UUID endpointId, UUID merchantId, Instant now);

        /** Claims due deliveries (FOR UPDATE SKIP LOCKED) and leases them until {@code leaseUntil}. */
        List<Claimed> claimDue(int limit, Instant now, Instant leaseUntil);

        void recordAttempt(Claimed claimed, Instant startedAt, Outcome outcome);

        void succeeded(Claimed claimed, Outcome outcome, Instant now);

        void retryLater(Claimed claimed, Outcome outcome, Instant nextAttemptAt, Instant now);

        void exhausted(Claimed claimed, Outcome outcome, Instant now);

        /** The endpoint was deleted while the delivery waited. */
        void canceled(Claimed claimed, Instant now);

        /** Our own dependency failed (e.g. signing secrets): undo the claim without charging the merchant an attempt. */
        void release(Claimed claimed, Instant retryAt);

        /** Endpoint health after an attempt; returns consecutive failures. */
        int recordHealth(UUID endpointId, UUID merchantId, boolean success, Instant now);

        void openCircuit(UUID endpointId, Instant until);

        /** Deliveries whose worker died mid-send become due again. */
        int recoverExpiredLeases(Instant now);

        List<DeliveryView> deliveries(UUID merchantId, UUID endpointId, String status, UUID before, int limit);

        /** Merchant-requested resend: due now; an exhausted delivery gets a fresh attempt. */
        boolean resend(UUID merchantId, UUID endpointId, UUID deliveryId, Instant now);
    }

    public interface WebhookSender {
        Outcome send(String url, byte[] body, String signatureHeader, UUID eventId);
    }

    public record Secrets(String current, String previous) {}

    public interface SigningSecrets {
        /** @throws IllegalStateException when merchant-service can't be reached (the attempt is retried later) */
        Optional<Secrets> forEndpoint(UUID endpointId, int secretVersion);
    }

    /** WebhookDeliveryAttempted for analytics; best effort, never blocks delivery. */
    public interface AttemptPublisher {
        void attempted(Claimed claimed, Outcome outcome, String resultingStatus, Instant nextAttemptAt, Instant attemptedAt);
    }
}
