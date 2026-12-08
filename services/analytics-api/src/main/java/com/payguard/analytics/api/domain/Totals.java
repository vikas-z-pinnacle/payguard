package com.payguard.analytics.api.domain;

/**
 * Sums from the rollups (V003). Counting rules (docs/04): every payment emits exactly one
 * outcome event, so attempts = approved + review + declined + failed.
 */
public record Totals(long attempts, long approved, long review, long declined, long fraudDeclined, long failed,
                     long unscored, long fraudScoreSum, long capturedCount, long capturedMinor,
                     long refundedCount, long refundedMinor) {

    public static final Totals ZERO = new Totals(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

    public Double approvalRate() {
        return attempts == 0 ? null : (double) approved / attempts;
    }

    public Double fraudDeclineRate() {
        return attempts == 0 ? null : (double) fraudDeclined / attempts;
    }

    /** Mean captured amount in minor units, rounded half up. */
    public Long averageTicket() {
        return capturedCount == 0 ? null : Math.round((double) capturedMinor / capturedCount);
    }

    public Double averageFraudScore() {
        return attempts == 0 ? null : (double) fraudScoreSum / attempts;
    }

    /** Value of a chart metric; null where the metric is undefined (no attempts or captures). */
    public Double metric(Metric metric) {
        return switch (metric) {
            case ATTEMPTS -> (double) attempts;
            case APPROVED -> (double) approved;
            case DECLINED -> (double) declined;
            case FRAUD_DECLINED -> (double) fraudDeclined;
            case APPROVAL_RATE -> approvalRate();
            case FRAUD_DECLINE_RATE -> fraudDeclineRate();
            case CAPTURED_AMOUNT -> (double) capturedMinor;
            case REFUNDED_AMOUNT -> (double) refundedMinor;
            case AVERAGE_TICKET -> averageTicket() == null ? null : averageTicket().doubleValue();
            case AVERAGE_FRAUD_SCORE -> averageFraudScore();
            case UNSCORED -> (double) unscored;
        };
    }
}
