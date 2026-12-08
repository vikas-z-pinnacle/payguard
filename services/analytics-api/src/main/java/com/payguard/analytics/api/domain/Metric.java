package com.payguard.analytics.api.domain;

import java.util.Arrays;
import java.util.Locale;

/** Chart metrics (dashboard-v1.yaml #/components/schemas/Metric). */
public enum Metric {
    ATTEMPTS, APPROVED, DECLINED, FRAUD_DECLINED, APPROVAL_RATE, FRAUD_DECLINE_RATE,
    CAPTURED_AMOUNT, REFUNDED_AMOUNT, AVERAGE_TICKET, AVERAGE_FRAUD_SCORE, UNSCORED;

    public String apiName() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Metric parse(String value) {
        return Arrays.stream(values()).filter(m -> m.apiName().equals(value)).findFirst()
                .orElseThrow(() -> AnalyticsException.invalid("invalid_metric", "Unknown metric '" + value + "'."));
    }
}
