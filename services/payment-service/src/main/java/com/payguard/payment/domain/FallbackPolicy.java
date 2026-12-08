package com.payguard.payment.domain;

import com.payguard.payment.domain.PaymentTypes.FraudDecision;
import com.payguard.payment.domain.PaymentTypes.FraudOutcome;
import com.payguard.payment.domain.PaymentTypes.MerchantConfig;
import java.util.List;

/**
 * What to do when fraud scoring is unavailable (timeout, circuit open, 5xx): the merchant's
 * fallback policy decides (ADR-0003). Approvals are marked {@code unscored} for re-scoring.
 */
public final class FallbackPolicy {

    public static final String RISK_UNAVAILABLE = "risk_unavailable";

    private FallbackPolicy() {}

    public static FraudOutcome decide(MerchantConfig config, long amountMinor) {
        boolean approve = switch (config.fallbackMode()) {
            case ALLOW_ALL -> true;
            case DECLINE_ALL -> false;
            case THRESHOLD -> amountMinor <= config.fallbackThresholdMinor();
        };
        return new FraudOutcome(approve ? FraudDecision.APPROVE : FraudDecision.DECLINE, 0,
                List.of(approve ? "fallback_approved" : RISK_UNAVAILABLE), true, true, null);
    }
}
