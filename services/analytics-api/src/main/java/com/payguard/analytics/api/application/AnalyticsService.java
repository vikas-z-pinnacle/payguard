package com.payguard.analytics.api.application;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.payguard.analytics.api.application.AnalyticsPorts.AnalyticsStore;
import com.payguard.analytics.api.application.AnalyticsPorts.AuditLog;
import com.payguard.analytics.api.application.AnalyticsPorts.Cursor;
import com.payguard.analytics.api.application.AnalyticsPorts.KeyedTotals;
import com.payguard.analytics.api.application.AnalyticsPorts.RangeTotals;
import com.payguard.analytics.api.application.AnalyticsPorts.Transaction;
import com.payguard.analytics.api.application.AnalyticsPorts.TransactionQuery;
import com.payguard.analytics.api.application.Views.Breakdown;
import com.payguard.analytics.api.application.Views.BreakdownRow;
import com.payguard.analytics.api.application.Views.FraudAlert;
import com.payguard.analytics.api.application.Views.Summary;
import com.payguard.analytics.api.application.Views.Timeseries;
import com.payguard.analytics.api.application.Views.TransactionPage;
import com.payguard.analytics.api.application.Views.TransactionRow;
import com.payguard.analytics.api.domain.Bucket;
import com.payguard.analytics.api.domain.Dimension;
import com.payguard.analytics.api.domain.Metric;
import com.payguard.analytics.api.domain.Scope;
import com.payguard.analytics.api.domain.TimeRange;
import com.payguard.analytics.api.domain.Totals;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Dashboard analytics use cases. Results are cached per pod: 10 s when the range touches the
 * last 5 minutes (still changing), 5 minutes for older ranges (immutable once ingested, apart
 * from late events). The cache key always includes the scope, so tenants never share entries.
 */
public class AnalyticsService {

    private static final Duration LIVE_EDGE = Duration.ofMinutes(5);

    private final AnalyticsStore store;
    private final AuditLog audit;
    private final Clock clock;
    private final String defaultCurrency;
    private final Cache<Object, Object> recent;
    private final Cache<Object, Object> historical;

    public AnalyticsService(AnalyticsStore store, AuditLog audit, Clock clock, String defaultCurrency,
                            Duration recentTtl, Duration historicalTtl, long maxEntries) {
        this.store = store;
        this.audit = audit;
        this.clock = clock;
        this.defaultCurrency = defaultCurrency;
        this.recent = Caffeine.newBuilder().expireAfterWrite(recentTtl).maximumSize(maxEntries).build();
        this.historical = Caffeine.newBuilder().expireAfterWrite(historicalTtl).maximumSize(maxEntries).build();
    }

    public Summary summary(String actor, Scope scope, TimeRange range, String currency) {
        audit(actor, scope, "summary");
        return cached(range, List.of("summary", scope, range, String.valueOf(currency)), () -> {
            Bucket.Source source = Bucket.totalsSource(range);
            TimeRange effective = source == Bucket.Source.HOUR ? range.aligned(Duration.ofHours(1)) : range.aligned(Duration.ofMinutes(1));
            String ccy = currency(scope, source, effective, currency);
            RangeTotals result = store.totals(scope, source, effective, ccy);
            Totals t = result.totals();
            Duration width = source == Bucket.Source.HOUR ? Duration.ofHours(1) : Duration.ofMinutes(1);
            Instant now = clock.instant();
            Instant asOf = result.newestBucket().map(b -> min(b.plus(width), now)).orElse(range.from());
            return new Summary(ccy, t.attempts(), t.approved(), t.declined(), t.fraudDeclined(),
                    t.approvalRate() == null ? 0.0 : t.approvalRate(), t.capturedMinor(), t.refundedMinor(),
                    t.averageTicket() == null ? 0L : t.averageTicket(), t.unscored(), asOf);
        });
    }

    public Timeseries timeseries(String actor, Scope scope, TimeRange range, String currency, List<Metric> metrics, int maxPoints) {
        audit(actor, scope, "timeseries");
        return cached(range, List.of("timeseries", scope, range, String.valueOf(currency), metrics, maxPoints), () -> {
            Bucket bucket = Bucket.choose(range, maxPoints);
            TimeRange aligned = range.aligned(bucket.size());
            String ccy = currency(scope, bucket.source(), aligned, currency);
            Map<Instant, Totals> data = store.series(scope, bucket, aligned, ccy);
            Instant now = clock.instant();
            List<Instant> timestamps = new ArrayList<>();
            for (Instant t = aligned.from(); t.isBefore(aligned.to()); t = t.plus(bucket.size())) timestamps.add(t);
            Map<String, List<Double>> series = new LinkedHashMap<>();
            for (Metric metric : metrics) {
                List<Double> values = new ArrayList<>(timestamps.size());
                for (Instant t : timestamps) {
                    // Buckets that haven't started yet have no data, not zero.
                    values.add(t.isAfter(now) ? null : data.getOrDefault(t, Totals.ZERO).metric(metric));
                }
                series.put(metric.apiName(), values);
            }
            return new Timeseries(bucket.apiName(), ccy, timestamps, series);
        });
    }

    public Breakdown breakdown(String actor, Scope scope, TimeRange range, String currency, Dimension dimension, int limit) {
        audit(actor, scope, "breakdown");
        return cached(range, List.of("breakdown", scope, range, String.valueOf(currency), dimension, limit), () -> {
            TimeRange aligned = range.aligned(dimension == Dimension.DECLINE_CODE ? Duration.ofSeconds(1) : Duration.ofHours(1));
            String ccy = currency(scope, Bucket.Source.HOUR, aligned, currency);
            List<KeyedTotals> groups = store.breakdown(scope, dimension, aligned, ccy);
            List<BreakdownRow> rows = new ArrayList<>();
            long otherAttempts = 0, otherApproved = 0, otherCaptured = 0;
            for (int i = 0; i < groups.size(); i++) {
                KeyedTotals g = groups.get(i);
                if (i < limit) {
                    rows.add(row(g.key().isEmpty() ? "unknown" : g.key(), g.attempts(), g.approved(), g.capturedMinor()));
                } else {
                    otherAttempts += g.attempts();
                    otherApproved += g.approved();
                    otherCaptured += g.capturedMinor();
                }
            }
            return new Breakdown(dimension.column(), rows, row("other", otherAttempts, otherApproved, otherCaptured));
        });
    }

    public TransactionPage transactions(String actor, Scope scope, TransactionQuery query) {
        audit(actor, scope, "transactions");
        List<Transaction> rows = store.transactions(scope, query);
        boolean more = rows.size() > query.limit();
        List<Transaction> page = more ? rows.subList(0, query.limit()) : rows;
        String next = null;
        if (more) {
            Transaction last = page.getLast();
            next = Cursors.encode(new Cursor(last.createdAt(), last.paymentId()));
        }
        List<TransactionRow> data = page.stream().map(Views::row).toList();
        return new TransactionPage(data, next);
    }

    public List<FraudAlert> fraudAlerts(String actor, Scope scope, Instant since, int limit) {
        audit(actor, scope, "fraud_alerts");
        Instant from = since != null ? since : clock.instant().minus(Duration.ofHours(24));
        return store.fraudAlerts(scope, from, limit).stream().map(Views::alert).toList();
    }

    private String currency(Scope scope, Bucket.Source source, TimeRange range, String requested) {
        if (requested != null) return requested;
        return store.dominantCurrency(scope, source, range).orElse(defaultCurrency);
    }

    private void audit(String actor, Scope scope, String operation) {
        if (scope.audited()) audit.analyticsRead(actor, scope, operation);
    }

    @SuppressWarnings("unchecked")
    private <T> T cached(TimeRange range, Object key, Supplier<T> compute) {
        boolean live = range.to().isAfter(clock.instant().minus(LIVE_EDGE));
        return (T) (live ? recent : historical).get(key, k -> compute.get());
    }

    private static BreakdownRow row(String key, long attempts, long approved, long captured) {
        return new BreakdownRow(key, attempts, approved, attempts == 0 ? 0.0 : (double) approved / attempts, captured);
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
