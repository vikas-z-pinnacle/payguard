package com.payguard.analytics.api.application;

import com.payguard.analytics.api.application.Views.Counters;
import com.payguard.analytics.api.application.Views.FraudAlert;
import com.payguard.analytics.api.application.Views.LiveFrame;
import com.payguard.analytics.api.application.Views.TransactionRow;
import com.payguard.analytics.api.domain.Scope;
import com.payguard.analytics.core.FraudDecisionView;
import com.payguard.analytics.core.PaymentEventView;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Live feed fan-out (ADR-0012). Events from this pod's broadcast consumer are folded into one
 * window per watched tenant (plus one platform window for ops); every tick (500 ms) each window
 * becomes a frame: exact counters + up to 50 sampled transactions. Fraud alerts bypass the
 * window and are pushed immediately. Tenants nobody watches cost nothing.
 */
public class LiveHub {

    public static final int SAMPLE_SIZE = 50;
    private static final String PLATFORM = "platform";

    /** One connected stream. Implementations must not block (the adapter queues and drops). */
    public interface Subscriber {
        void frame(LiveFrame frame);

        void alert(FraudAlert alert);
    }

    private final Clock clock;
    private final String defaultCurrency;
    private final Map<String, Channel> channels = new ConcurrentHashMap<>();

    public LiveHub(Clock clock, String defaultCurrency) {
        this.clock = clock;
        this.defaultCurrency = defaultCurrency;
    }

    /** @return the unsubscribe action */
    public Runnable subscribe(Scope scope, Subscriber subscriber) {
        String key = key(scope);
        channels.compute(key, (k, existing) -> {
            Channel c = existing != null ? existing : new Channel(clock.instant());
            c.subscribers.add(subscriber);
            return c;
        });
        return () -> channels.computeIfPresent(key, (k, c) -> {
            c.subscribers.remove(subscriber);
            return c.subscribers.isEmpty() ? null : c;
        });
    }

    public void onPayment(PaymentEventView event) {
        boolean outcome = event.isOutcome();
        boolean captured = "PaymentCaptured".equals(event.eventType());
        if (!outcome && !captured) return;
        Channel merchant = channels.get(event.merchantId().toString());
        if (merchant != null) merchant.window.get().add(event, outcome, captured);
        Channel platform = channels.get(PLATFORM);
        if (platform != null) platform.window.get().add(event, outcome, captured);
    }

    public void onFraudDecision(FraudDecisionView decision) {
        if (!decision.isAlert()) return;
        FraudAlert alert = Views.alert(decision);
        for (String key : List.of(decision.merchantId().toString(), PLATFORM)) {
            Channel c = channels.get(key);
            if (c != null) c.subscribers.forEach(s -> s.alert(alert));
        }
    }

    /** Closes the current window of every watched channel and hands each subscriber its frame. */
    public void tick() {
        Instant now = clock.instant();
        for (Channel c : channels.values()) {
            Window closed = c.window.getAndSet(new Window(now));
            LiveFrame frame = closed.toFrame(now, defaultCurrency);
            c.subscribers.forEach(s -> s.frame(frame));
        }
    }

    public int subscriberCount() {
        return channels.values().stream().mapToInt(c -> c.subscribers.size()).sum();
    }

    private static String key(Scope scope) {
        return switch (scope) {
            case Scope.Merchant m -> m.merchantId().toString();
            case Scope.Platform p -> PLATFORM;
        };
    }

    private static final class Channel {
        final Set<Subscriber> subscribers = ConcurrentHashMap.newKeySet();
        final AtomicReference<Window> window;

        Channel(Instant start) {
            this.window = new AtomicReference<>(new Window(start));
        }
    }

    /** Accumulates one 500 ms window. Synchronised: the Kafka thread adds, the ticker closes. */
    private static final class Window {
        final Instant start;
        long attempts, approved, declined, fraudDeclined, seen;
        final Map<String, Long> capturedByCurrency = new HashMap<>();
        final List<TransactionRow> sample = new ArrayList<>(SAMPLE_SIZE);

        Window(Instant start) {
            this.start = start;
        }

        synchronized void add(PaymentEventView e, boolean outcome, boolean captured) {
            if (captured) capturedByCurrency.merge(e.currency(), e.eventAmountMinor(), Long::sum);
            if (!outcome) return;
            attempts++;
            switch (e.eventType()) {
                case "PaymentAuthorized" -> approved++;
                case "PaymentDeclined" -> {
                    declined++;
                    if ("FRAUD".equals(e.declineSource())) fraudDeclined++;
                }
                default -> { }
            }
            // Reservoir sampling: every transaction in the window is equally likely to be shown.
            seen++;
            if (sample.size() < SAMPLE_SIZE) {
                sample.add(Views.row(e));
            } else {
                long slot = ThreadLocalRandom.current().nextLong(seen);
                if (slot < SAMPLE_SIZE) sample.set((int) slot, Views.row(e));
            }
        }

        synchronized LiveFrame toFrame(Instant end, String defaultCurrency) {
            String currency = capturedByCurrency.entrySet().stream().max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey).orElse(defaultCurrency);
            Counters counters = new Counters(attempts, approved, declined, fraudDeclined,
                    capturedByCurrency.getOrDefault(currency, 0L), currency);
            return new LiveFrame(start, end, counters, List.copyOf(sample), seen > SAMPLE_SIZE);
        }
    }
}
