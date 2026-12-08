package com.payguard.fraud.domain;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Velocity features per entity (including the current attempt). An entity is null when the
 * request didn't carry it or its lookup failed; {@code degraded} says which of the two.
 */
public record VelocityFeatures(Entity card, Entity ip, Entity device, Entity email, boolean degraded) {

    /** count60m is the sliding-window estimate; distinct is exact within the entity's window. */
    public record Entity(long count60m, long count24h, long amount24h, long distinct) {}

    public static VelocityFeatures unavailable() {
        return new VelocityFeatures(null, null, null, null, true);
    }

    /** Flat feature vector, published with the decision for offline model training. */
    public Map<String, Double> asVector() {
        Map<String, Double> v = new LinkedHashMap<>();
        put(v, "card", card);
        put(v, "ip", ip);
        put(v, "device", device);
        put(v, "email", email);
        return v;
    }

    private static void put(Map<String, Double> v, String prefix, Entity e) {
        if (e == null) return;
        v.put(prefix + "_count_60m", (double) e.count60m());
        v.put(prefix + "_count_24h", (double) e.count24h());
        v.put(prefix + "_amount_24h", (double) e.amount24h());
        v.put(prefix + "_distinct", (double) e.distinct());
    }
}
