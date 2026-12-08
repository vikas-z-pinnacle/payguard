package com.payguard.notification.application;

import com.payguard.notification.application.NotificationPorts.AttemptPublisher;
import com.payguard.notification.application.NotificationPorts.Claimed;
import com.payguard.notification.application.NotificationPorts.DeliveryStore;
import com.payguard.notification.application.NotificationPorts.Outcome;
import com.payguard.notification.application.NotificationPorts.Secrets;
import com.payguard.notification.application.NotificationPorts.SigningSecrets;
import com.payguard.notification.application.NotificationPorts.WebhookSender;
import com.payguard.notification.domain.DeliveryRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends due deliveries. Each round claims a batch (FOR UPDATE SKIP LOCKED, so pods never send the
 * same delivery concurrently), leases it, sends on virtual threads with at most
 * {@code perEndpointConcurrency} requests in flight per endpoint (a slow merchant can't take every
 * slot), then records the outcome. A pod that dies mid-send leaves leases that expire and are
 * re-queued: delivery is at-least-once, and merchants deduplicate on the event id.
 */
public class Dispatcher {

    private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);
    /** Retry delay when the failure was ours (secrets unavailable), not the merchant's. */
    static final Duration INTERNAL_RETRY = Duration.ofSeconds(5);

    private final DeliveryStore store;
    private final WebhookSender sender;
    private final SigningSecrets secrets;
    private final AttemptPublisher publisher;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final ExecutorService executor;
    private final int batchSize;
    private final int perEndpointConcurrency;
    private final Duration lease;
    private final Map<UUID, Semaphore> endpointPermits = new ConcurrentHashMap<>();

    public Dispatcher(DeliveryStore store, WebhookSender sender, SigningSecrets secrets, AttemptPublisher publisher, TransactionTemplate tx,
                      Clock clock, ExecutorService executor, int batchSize, int perEndpointConcurrency, Duration lease) {
        this.store = store;
        this.sender = sender;
        this.secrets = secrets;
        this.publisher = publisher;
        this.tx = tx;
        this.clock = clock;
        this.executor = executor;
        this.batchSize = batchSize;
        this.perEndpointConcurrency = perEndpointConcurrency;
        this.lease = lease;
    }

    /** One round. @return deliveries attempted (0 = nothing due) */
    public int runOnce() {
        Instant now = clock.instant();
        List<Claimed> claimed = tx.execute(s -> {
            store.bindSystem();
            store.recoverExpiredLeases(now);
            return store.claimDue(batchSize, now, now.plus(lease));
        });
        if (claimed == null || claimed.isEmpty()) return 0;
        List<Future<?>> inFlight = new ArrayList<>(claimed.size());
        for (Claimed c : claimed) inFlight.add(executor.submit(() -> deliver(c)));
        for (Future<?> f : inFlight) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (java.util.concurrent.ExecutionException e) {
                log.error("Delivery task failed", e.getCause());
            }
        }
        return claimed.size();
    }

    void deliver(Claimed c) {
        Semaphore permits = endpointPermits.computeIfAbsent(c.endpointId(), id -> new Semaphore(perEndpointConcurrency));
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return; // lease expiry re-queues it
        }
        try {
            Instant started = clock.instant();
            Outcome outcome = attempt(c, started);
            finish(c, outcome, started);
        } finally {
            permits.release();
        }
    }

    private Outcome attempt(Claimed c, Instant started) {
        Optional<Secrets> s;
        try {
            s = secrets.forEndpoint(c.endpointId(), c.secretVersion());
        } catch (RuntimeException e) {
            return new Outcome(null, "secret_unavailable", 0, null);
        }
        if (s.isEmpty()) return new Outcome(null, "endpoint_deleted", 0, null);
        List<String> keys = s.get().previous() == null ? List.of(s.get().current()) : List.of(s.get().current(), s.get().previous());
        String signature = DeliveryRules.signature(started.getEpochSecond(), c.body(), keys);
        return sender.send(c.url(), c.body(), signature, c.eventId());
    }

    private void finish(Claimed c, Outcome outcome, Instant started) {
        Instant now = clock.instant();
        if ("secret_unavailable".equals(outcome.errorCode())) {
            tx.executeWithoutResult(s -> {
                store.bindSystem();
                store.release(c, now.plus(INTERNAL_RETRY));
            });
            return;
        }
        if ("endpoint_deleted".equals(outcome.errorCode())) {
            tx.executeWithoutResult(s -> {
                store.bindSystem();
                store.canceled(c, now);
            });
            return;
        }
        boolean ok = DeliveryRules.success(outcome.httpStatus());
        Optional<Instant> next = ok ? Optional.empty() : DeliveryRules.nextAttempt(c.attempt(), c.eventCreatedAt(), now);
        String status = ok ? "SUCCEEDED" : next.isPresent() ? "FAILED_RETRYING" : "EXHAUSTED";
        tx.executeWithoutResult(s -> {
            store.bindSystem();
            store.recordAttempt(c, started, outcome);
            switch (status) {
                case "SUCCEEDED" -> store.succeeded(c, outcome, now);
                case "FAILED_RETRYING" -> store.retryLater(c, outcome, next.orElseThrow(), now);
                default -> store.exhausted(c, outcome, now);
            }
            int failures = store.recordHealth(c.endpointId(), c.merchantId(), ok, now);
            DeliveryRules.circuitOpenFor(failures).ifPresent(d -> store.openCircuit(c.endpointId(), now.plus(d)));
        });
        publisher.attempted(c, outcome, status, next.orElse(null), started);
    }
}
