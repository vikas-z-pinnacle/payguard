package com.payguard.analytics.api.application;

import com.payguard.analytics.api.domain.Bucket;
import com.payguard.analytics.api.domain.Dimension;
import com.payguard.analytics.api.domain.Scope;
import com.payguard.analytics.api.domain.TimeRange;
import com.payguard.analytics.api.domain.Totals;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Outbound ports of analytics-api and the shapes they return. */
public final class AnalyticsPorts {

    private AnalyticsPorts() {}

    /** Totals plus the newest minute with data in the range (freshness). */
    public record RangeTotals(Totals totals, Optional<Instant> newestBucket) {}

    public record KeyedTotals(String key, long attempts, long approved, long capturedMinor) {}

    /** Row of payments_latest; times in UTC. */
    public record Transaction(UUID merchantId, UUID paymentId, String status, long amountMinor, long amountCapturedMinor,
                              long amountRefundedMinor, String currency, String cardBrand, String ipCountry, String deviceType,
                              String fraudDecision, int fraudScore, String declineCode, Instant createdAt) {}

    /** Keyset position: rows strictly older than (createdAt, paymentId). */
    public record Cursor(Instant createdAt, UUID paymentId) {}

    public record TransactionQuery(TimeRange range, Set<String> statuses, Integer minFraudScore, int limit, Cursor after) {}

    public record Alert(UUID merchantId, UUID paymentId, String decision, int score, List<String> reasons, boolean degraded,
                        long amountMinor, String currency, Instant decidedAt) {}

    /** Read side over ClickHouse. Every method takes the caller's scope; there is no unscoped read. */
    public interface AnalyticsStore {

        /** The currency with the most activity in the range, if any. */
        Optional<String> dominantCurrency(Scope scope, Bucket.Source source, TimeRange range);

        RangeTotals totals(Scope scope, Bucket.Source source, TimeRange range, String currency);

        /** Bucket start → totals; buckets without rows are absent. */
        Map<Instant, Totals> series(Scope scope, Bucket bucket, TimeRange alignedRange, String currency);

        /** Groups sorted by attempts, descending (all groups; the service cuts the top N). */
        List<KeyedTotals> breakdown(Scope scope, Dimension dimension, TimeRange range, String currency);

        /** Newest first; returns up to {@code limit + 1} rows so the caller can tell if there are more. */
        List<Transaction> transactions(Scope scope, TransactionQuery query);

        List<Alert> fraudAlerts(Scope scope, Instant since, int limit);
    }

    /** Record of who read whose data (ops reads across tenants). */
    public interface AuditLog {
        void analyticsRead(String actor, Scope scope, String operation);
    }

    /** Live-stream concurrency limit per user, shared by all pods. */
    public interface StreamLimiter {
        boolean tryAcquire(String userSub, String streamId);

        void heartbeat(String userSub, String streamId);

        void release(String userSub, String streamId);
    }
}
