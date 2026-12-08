package com.payguard.analytics.api.domain;

import java.time.Duration;

/**
 * Time-series bucket sizes and the rollup each reads (V003): minute buckets come from the
 * minute table, hour and day buckets from the hour table, which is ~60x smaller per day.
 */
public enum Bucket {
    MINUTE("minute", Duration.ofMinutes(1), Source.MINUTE),
    FIVE_MINUTES("five_minutes", Duration.ofMinutes(5), Source.MINUTE),
    HOUR("hour", Duration.ofHours(1), Source.HOUR),
    DAY("day", Duration.ofDays(1), Source.HOUR);

    /** Which rollup a query reads. */
    public enum Source { MINUTE, HOUR }

    private final String apiName;
    private final Duration size;
    private final Source source;

    Bucket(String apiName, Duration size, Source source) {
        this.apiName = apiName;
        this.size = size;
        this.source = source;
    }

    public String apiName() {
        return apiName;
    }

    public Duration size() {
        return size;
    }

    public Source source() {
        return source;
    }

    /** Number of buckets covering the range once aligned. */
    public long points(TimeRange range) {
        TimeRange a = range.aligned(size);
        return a.length().toSeconds() / size.toSeconds();
    }

    /** The finest bucket that keeps the series within {@code maxPoints} (contract: never more). */
    public static Bucket choose(TimeRange range, int maxPoints) {
        for (Bucket b : values()) {
            if (b.points(range) <= maxPoints) return b;
        }
        throw AnalyticsException.invalid("too_many_points",
                "Even daily buckets exceed max_points=" + maxPoints + " for this range; shorten the range or raise max_points.");
    }

    /**
     * Rollup for totals over a whole range: the minute table up to 31 days (exact to the
     * minute), the hour table beyond (range widened to whole hours).
     */
    public static Source totalsSource(TimeRange range) {
        return range.length().compareTo(Duration.ofDays(31)) <= 0 ? Source.MINUTE : Source.HOUR;
    }
}
