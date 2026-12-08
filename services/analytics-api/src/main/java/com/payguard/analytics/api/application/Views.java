package com.payguard.analytics.api.application;

import com.payguard.analytics.api.application.AnalyticsPorts.Alert;
import com.payguard.analytics.api.application.AnalyticsPorts.Transaction;
import com.payguard.analytics.core.FraudDecisionView;
import com.payguard.analytics.core.PaymentEventView;
import com.payguard.common.db.ApiIds;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Response shapes of contracts/openapi/dashboard/dashboard-v1.yaml (field names become
 * snake_case in JSON). Ids are rendered in their public form (pay_...).
 */
public final class Views {

    private Views() {}

    public record Summary(String currency, long attempts, long approved, long declined, long fraudDeclined, double approvalRate,
                          long capturedAmount, long refundedAmount, long averageTicket, long unscored, Instant asOf) {}

    public record Timeseries(String bucket, String currency, List<Instant> timestamps, Map<String, List<Double>> series) {}

    public record BreakdownRow(String key, long attempts, long approved, double approvalRate, long capturedAmount) {}

    public record Breakdown(String dimension, List<BreakdownRow> rows, BreakdownRow other) {}

    public record TransactionRow(String paymentId, UUID merchantId, String status, long amount, long amountCaptured,
                                 long amountRefunded, String currency, String cardBrand, String ipCountry, String deviceType,
                                 String fraudDecision, int fraudScore, String declineCode, Instant createdAt) {}

    public record TransactionPage(List<TransactionRow> data, String nextCursor) {}

    public record FraudAlert(String paymentId, UUID merchantId, String decision, int score, List<String> reasons,
                             boolean degraded, long amount, String currency, Instant decidedAt) {}

    public record Counters(long attempts, long approved, long declined, long fraudDeclined, long capturedAmount, String currency) {}

    public record LiveFrame(Instant windowStart, Instant windowEnd, Counters counters, List<TransactionRow> sample, boolean sampled) {}

    public static TransactionRow row(Transaction t) {
        return new TransactionRow(ApiIds.encode(ApiIds.PAYMENT, t.paymentId()), t.merchantId(), lower(t.status()), t.amountMinor(),
                t.amountCapturedMinor(), t.amountRefundedMinor(), t.currency(), t.cardBrand(), t.ipCountry(), t.deviceType(),
                lower(t.fraudDecision()), t.fraudScore(), blankToNull(t.declineCode()), t.createdAt());
    }

    public static TransactionRow row(PaymentEventView v) {
        return new TransactionRow(ApiIds.encode(ApiIds.PAYMENT, v.paymentId()), v.merchantId(), lower(v.status()), v.amountMinor(),
                v.amountCapturedMinor(), v.amountRefundedMinor(), v.currency(), v.cardBrand(), v.ipCountry(), v.deviceType(),
                lower(v.fraudDecision()), v.fraudScore(), blankToNull(v.declineCode()), v.createdAt());
    }

    public static FraudAlert alert(Alert a) {
        return new FraudAlert(ApiIds.encode(ApiIds.PAYMENT, a.paymentId()), a.merchantId(), lower(a.decision()), a.score(),
                a.reasons(), a.degraded(), a.amountMinor(), a.currency(), a.decidedAt());
    }

    public static FraudAlert alert(FraudDecisionView v) {
        return new FraudAlert(ApiIds.encode(ApiIds.PAYMENT, v.paymentId()), v.merchantId(), lower(v.decision()), v.score(),
                v.reasons(), v.degraded(), v.amountMinor(), v.currency(), v.decidedAt());
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
