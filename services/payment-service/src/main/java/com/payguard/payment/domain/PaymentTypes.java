package com.payguard.payment.domain;

import java.util.List;
import java.util.UUID;

/** Value types of the payment domain. Pure Java. */
public final class PaymentTypes {

    private PaymentTypes() {}

    public enum Status {
        AUTHORIZING, REQUIRES_REVIEW, AUTHORIZED, CAPTURED, PARTIALLY_REFUNDED, REFUNDED, DECLINED, FAILED, CANCELED, REVERSED
    }

    public enum CaptureMethod { AUTOMATIC, MANUAL }

    public enum FraudDecision { APPROVE, REVIEW, DECLINE }

    /** Card attributes taken ONLY from vault-signed metadata (ADR-0022 §5). */
    public record Card(String token, String fingerprint, String brand, String bin, String last4, int expMonth, int expYear,
            String country, String funding) {}

    /** Shopper signals; identifiers are keyed hashes (ADR-0021). */
    public record Shopper(String emailHash, String phoneHash, String ipHash, String ipCountry, String deviceHash,
            String deviceType, String billingCountry) {}

    public record FraudOutcome(FraudDecision decision, int score, List<String> reasons, boolean degraded, boolean unscored,
            String modelVersion) {}

    public enum FallbackMode { THRESHOLD, ALLOW_ALL, DECLINE_ALL }

    public enum MerchantStatus { ACTIVE, SUSPENDED, FROZEN, CLOSED }

    public record MerchantConfig(UUID merchantId, MerchantStatus status, String defaultCurrency, FallbackMode fallbackMode,
            long fallbackThresholdMinor, int reviewScore, int declineScore, boolean payoutsEnabled) {}

    /** What the acquirer said. UNKNOWN = timeout or lost response: resolved later by status query. */
    public sealed interface AcquirerResult {
        record Approved(String reference) implements AcquirerResult {}
        record Declined(String code) implements AcquirerResult {}
        record Failed(String code) implements AcquirerResult {}
        record Unknown() implements AcquirerResult {}
    }

    /** Domain events; the outbound adapter maps them to Avro (docs/04, docs/05). */
    public sealed interface PaymentEvent {
        record Authorized() implements PaymentEvent {}
        record RequiresReview() implements PaymentEvent {}
        record Declined(boolean byFraud, String code) implements PaymentEvent {}
        record Failed(String code) implements PaymentEvent {}
        record Captured(long amountMinor) implements PaymentEvent {}
        record Canceled(String reason) implements PaymentEvent {}
        record Reversed(String reason, long amountMinor) implements PaymentEvent {}
        record RefundSucceeded(UUID refundId, long amountMinor, String reason) implements PaymentEvent {}
        record RefundFailed(UUID refundId, long amountMinor, String code) implements PaymentEvent {}
    }

    public record Transition(Status from, Status to, String reason) {}

    /** A business rule violation with a stable code (mapped to 409/422 by the web adapter). */
    public static class DomainException extends RuntimeException {
        private final String code;

        public DomainException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() { return code; }
    }
}
