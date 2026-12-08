package com.payguard.analytics.api.adapter.in.web;

import com.payguard.analytics.api.application.AnalyticsPorts.TransactionQuery;
import com.payguard.analytics.api.application.AnalyticsService;
import com.payguard.analytics.api.application.Cursors;
import com.payguard.analytics.api.application.Views.Breakdown;
import com.payguard.analytics.api.application.Views.FraudAlert;
import com.payguard.analytics.api.application.Views.Summary;
import com.payguard.analytics.api.application.Views.Timeseries;
import com.payguard.analytics.api.application.Views.TransactionPage;
import com.payguard.analytics.api.domain.AnalyticsException;
import com.payguard.analytics.api.domain.Dimension;
import com.payguard.analytics.api.domain.Metric;
import com.payguard.analytics.api.domain.Scope;
import com.payguard.analytics.api.domain.TimeRange;
import com.payguard.common.web.Caller;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Analytics endpoints of contracts/openapi/dashboard/dashboard-v1.yaml (reached through the gateway BFF). */
@RestController
@RequestMapping("/dashboard/v1/analytics")
public class AnalyticsController {

    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");

    private final AnalyticsService analytics;

    public AnalyticsController(AnalyticsService analytics) {
        this.analytics = analytics;
    }

    @GetMapping("/summary")
    public Summary summary(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                           @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                           @RequestParam(required = false) String currency) {
        return analytics.summary(caller.subject(), scope(caller, merchantId), range(from, to), currency(currency));
    }

    @GetMapping("/timeseries")
    public Timeseries timeseries(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                 @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                 @RequestParam(required = false) String currency, @RequestParam(required = false) String metrics,
                                 @RequestParam(name = "max_points", required = false, defaultValue = "500") int maxPoints) {
        if (maxPoints < 10 || maxPoints > 2000) throw AnalyticsException.invalid("invalid_max_points", "max_points must be 10..2000.");
        if (metrics == null || metrics.isBlank()) throw AnalyticsException.invalid("metrics_required", "metrics is required.");
        List<Metric> parsed = Arrays.stream(metrics.split(",")).map(String::trim).map(Metric::parse).distinct().toList();
        if (parsed.size() > 4) throw AnalyticsException.invalid("too_many_metrics", "At most 4 metrics per request.");
        return analytics.timeseries(caller.subject(), scope(caller, merchantId), range(from, to), currency(currency), parsed, maxPoints);
    }

    @GetMapping("/breakdown")
    public Breakdown breakdown(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                               @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                               @RequestParam(required = false) String currency, @RequestParam(required = false) String dimension,
                               @RequestParam(required = false, defaultValue = "10") int limit) {
        if (limit < 1 || limit > 50) throw AnalyticsException.invalid("invalid_limit", "limit must be 1..50.");
        if (dimension == null) throw AnalyticsException.invalid("dimension_required", "dimension is required.");
        return analytics.breakdown(caller.subject(), scope(caller, merchantId), range(from, to), currency(currency),
                Dimension.parse(dimension), limit);
    }

    @GetMapping("/transactions")
    public TransactionPage transactions(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                        @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                        @RequestParam(required = false) String status,
                                        @RequestParam(name = "min_fraud_score", required = false) Integer minFraudScore,
                                        @RequestParam(required = false, defaultValue = "100") int limit,
                                        @RequestParam(required = false) String cursor) {
        if (limit < 1 || limit > 500) throw AnalyticsException.invalid("invalid_limit", "limit must be 1..500.");
        if (minFraudScore != null && (minFraudScore < 0 || minFraudScore > 100)) {
            throw AnalyticsException.invalid("invalid_min_fraud_score", "min_fraud_score must be 0..100.");
        }
        if (cursor != null && cursor.length() > 200) throw AnalyticsException.invalid("invalid_cursor", "The cursor is not valid.");
        Set<String> statuses = status == null || status.isBlank() ? Set.of()
                : new LinkedHashSet<>(Arrays.stream(status.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList());
        TransactionQuery query = new TransactionQuery(range(from, to), statuses, minFraudScore, limit, Cursors.decode(cursor));
        return analytics.transactions(caller.subject(), scope(caller, merchantId), query);
    }

    @GetMapping("/fraud-alerts")
    public List<FraudAlert> fraudAlerts(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                        @RequestParam(required = false) String since,
                                        @RequestParam(required = false, defaultValue = "50") int limit) {
        if (limit < 1 || limit > 200) throw AnalyticsException.invalid("invalid_limit", "limit must be 1..200.");
        return analytics.fraudAlerts(caller.subject(), scope(caller, merchantId), since == null ? null : instant("since", since), limit);
    }

    static Scope scope(Caller caller, String merchantId) {
        UUID requested = null;
        if (merchantId != null) {
            try {
                requested = UUID.fromString(merchantId);
            } catch (IllegalArgumentException e) {
                throw AnalyticsException.invalid("invalid_merchant_id", "merchant_id must be a UUID.");
            }
        }
        return Scope.resolve(caller.merchantId(), caller.roles(), caller.authType(), requested);
    }

    private static TimeRange range(String from, String to) {
        if (from == null || to == null) throw AnalyticsException.invalid("invalid_range", "'from' and 'to' are required.");
        return TimeRange.of(instant("from", from), instant("to", to));
    }

    private static Instant instant(String name, String value) {
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            throw AnalyticsException.invalid("invalid_" + name, "'" + name + "' must be an RFC 3339 date-time.");
        }
    }

    private static String currency(String value) {
        if (value == null) return null;
        if (!CURRENCY.matcher(value).matches()) throw AnalyticsException.invalid("invalid_currency", "currency must be an ISO 4217 code.");
        return value;
    }
}
