package com.payguard.gateway.edge;

import com.payguard.gateway.routing.RouteTable.Audience;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-upstream concurrency limit (ADR-0016 §3): over the limit the gateway answers 503 with
 * Retry-After immediately instead of queueing until timeouts. Dashboard traffic is shed first: it
 * may only use 70 % of an upstream's slots, keeping the rest for the merchant API.
 * A fixed limit per pod for now; the adaptive (gradient) limit needs Phase 7 load-test data.
 */
public class LoadShedder {

    static final double DASHBOARD_SHARE = 0.7;

    private final int limit;
    private final Map<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();

    public LoadShedder(int limit) {
        this.limit = limit;
    }

    /** @return a permit to release when the upstream call ends, or null if shed */
    public Runnable tryAcquire(String upstream, Audience audience) {
        AtomicInteger counter = inFlight.computeIfAbsent(upstream, u -> new AtomicInteger());
        int max = audience == Audience.DASHBOARD ? (int) (limit * DASHBOARD_SHARE) : limit;
        while (true) {
            int current = counter.get();
            if (current >= max) return null;
            if (counter.compareAndSet(current, current + 1)) return counter::decrementAndGet;
        }
    }

    public int inFlight(String upstream) {
        AtomicInteger c = inFlight.get(upstream);
        return c == null ? 0 : c.get();
    }
}
