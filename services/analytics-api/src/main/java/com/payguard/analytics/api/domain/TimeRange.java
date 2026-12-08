package com.payguard.analytics.api.domain;

import java.time.Duration;
import java.time.Instant;

/** Half-open [from, to). Requests are limited to 400 days via {@link #of}. */
public record TimeRange(Instant from, Instant to) {

    public static final Duration MAX = Duration.ofDays(400);

    public TimeRange {
        if (from == null || to == null) throw AnalyticsException.invalid("invalid_range", "'from' and 'to' are required.");
        if (!from.isBefore(to)) throw AnalyticsException.invalid("invalid_range", "'from' must be before 'to'.");
    }

    /** A range requested by a client (dashboard contract: at most 400 days). */
    public static TimeRange of(Instant from, Instant to) {
        TimeRange range = new TimeRange(from, to);
        if (range.length().compareTo(MAX) > 0) throw AnalyticsException.invalid("range_too_long", "The maximum range is 400 days.");
        return range;
    }

    public Duration length() {
        return Duration.between(from, to);
    }

    /** Widened to whole buckets: from floored, to ceiled. */
    public TimeRange aligned(Duration bucket) {
        long size = bucket.toSeconds();
        long start = Math.floorDiv(from.getEpochSecond(), size) * size;
        long end = Math.floorDiv(to.getEpochSecond() + size - 1 + (to.getNano() > 0 ? 1 : 0), size) * size;
        return new TimeRange(Instant.ofEpochSecond(start), Instant.ofEpochSecond(Math.max(end, start + size)));
    }
}
