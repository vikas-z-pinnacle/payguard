package com.payguard.fraud.domain;

import java.util.UUID;

/** Everything the engine may use about one payment attempt. Identifiers are keyed hashes, never raw PII. */
public record ScoringInput(
        UUID paymentId,
        UUID merchantId,
        long amountMinor,
        String currency,
        Card card,
        String emailHash,
        String ipHash,
        String ipCountry,
        String deviceHash,
        String deviceType,
        String billingCountry,
        Thresholds thresholds) {

    public record Card(String fingerprint, String bin, String brand, String country, String funding) {}

    /** Merchant policy: score >= review -> REVIEW; score >= decline -> DECLINE. */
    public record Thresholds(int reviewScore, int declineScore) {
        public Thresholds {
            if (reviewScore < 0 || declineScore > 100 || reviewScore >= declineScore) {
                throw new IllegalArgumentException("Require 0 <= review_score < decline_score <= 100");
            }
        }
    }
}
