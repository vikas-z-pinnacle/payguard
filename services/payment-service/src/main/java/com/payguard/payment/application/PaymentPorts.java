package com.payguard.payment.application;

import com.payguard.payment.domain.Payment;
import com.payguard.payment.domain.PaymentTypes.AcquirerResult;
import com.payguard.payment.domain.PaymentTypes.Card;
import com.payguard.payment.domain.PaymentTypes.FraudOutcome;
import com.payguard.payment.domain.PaymentTypes.MerchantConfig;
import com.payguard.payment.domain.PaymentTypes.PaymentEvent;
import com.payguard.payment.domain.PaymentTypes.Shopper;
import com.payguard.payment.domain.RefundAndPayout.Payout;
import com.payguard.payment.domain.RefundAndPayout.Refund;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Ports of the payment application layer (implemented by adapters). */
public final class PaymentPorts {

    private PaymentPorts() {}

    /** Thrown when an optimistic-lock update matched 0 rows. */
    public static final class ConcurrentUpdateException extends RuntimeException {
        public ConcurrentUpdateException(String message) { super(message); }
    }

    public record IdempotencyRecord(UUID merchantId, String key, byte[] fingerprint, String resourceType, UUID resourceId) {}

    public interface PaymentStore {
        void merchantContext(UUID merchantId);

        void systemContext();

        void insert(Payment payment);

        /** Optimistic update (WHERE version = :version) + status history; throws ConcurrentUpdateException. */
        void update(Payment payment);

        Optional<Payment> find(UUID paymentId);

        List<Payment> list(UUID merchantId, UUID beforeId, int limit);

        /** System context: AUTHORIZING payments older than the given age (recovery). */
        List<Payment> staleAuthorizing(Duration olderThan, int limit);

        /** Payments awaiting a fraud review, oldest first (system context; ops only). */
        List<Payment> underReview(UUID merchantId, UUID afterId, int limit);

        /** Reviews older than {@code olderThan} (auto-reject). */
        List<Payment> expiredReviews(Duration olderThan, int limit);

        /** Returns false if (merchant, key) already exists: the database idempotency guarantee. */
        boolean insertIdempotencyKey(IdempotencyRecord record);

        Optional<IdempotencyRecord> findIdempotencyKey(UUID merchantId, String key);

        void insertRefund(Refund refund);

        void updateRefund(Refund refund);

        Optional<Refund> findRefund(UUID refundId);

        void insertPayout(Payout payout);

        void updatePayout(Payout payout);

        Optional<Payout> findPayout(UUID payoutId);

        Optional<MerchantConfig> merchantConfig(UUID merchantId);

        /** Projection of merchants.merchant.state.v1; the newest version wins. */
        void upsertMerchantConfig(MerchantConfig config, long version);
    }

    /** Fast-path idempotency in redis-core (Lua contracts). Never the guarantee; failures degrade to the DB. */
    public interface IdempotencyCache {
        sealed interface Claim {
            record Claimed() implements Claim {}
            record InProgress() implements Claim {}
            record Completed(String resourceType, UUID resourceId, int httpStatus) implements Claim {}
            record Mismatch() implements Claim {}
            record Unavailable() implements Claim {}
        }

        Claim claim(UUID merchantId, String key, String fingerprintHex);

        void complete(UUID merchantId, String key, String fingerprintHex, String resourceType, UUID resourceId, int httpStatus);

        void release(UUID merchantId, String key, String fingerprintHex);
    }

    /** Synchronous fraud scoring (ADR-0003). Throws FraudUnavailableException on timeout/circuit open/5xx. */
    public interface FraudScoring {
        FraudOutcome score(UUID paymentId, UUID merchantId, long amountMinor, String currency, Card card, Shopper shopper,
                MerchantConfig policy);
    }

    public static final class FraudUnavailableException extends RuntimeException {
        public FraudUnavailableException(String message, Throwable cause) { super(message, cause); }
    }

    /** Acquirer connector. The payment id is the acquirer idempotency key; timeouts return UNKNOWN. */
    public interface Acquirer {
        AcquirerResult authorize(UUID paymentId, Card card, long amountMinor, String currency, boolean capture);

        AcquirerResult capture(UUID paymentId, long amountMinor);

        AcquirerResult voidAuthorization(UUID paymentId);

        AcquirerResult refund(UUID refundId, UUID paymentId, long amountMinor);

        /** Outcome of an earlier authorize call, looked up by payment id (recovery). */
        AcquirerResult status(UUID paymentId);
    }

    /** Verifies vault-signed card metadata (ADR-0022 §5). */
    public interface CardMetadataVerifier {
        Card verify(String token, String signedMetadata);
    }

    public static final class InvalidCardMetadataException extends RuntimeException {
        public InvalidCardMetadataException(String message) { super(message); }
    }

    /** Domain events into the outbox, in the caller's transaction. */
    public interface PaymentEventsOutbox {
        void paymentEvents(Payment payment, List<PaymentEvent> events);

        void payoutRequested(Payout payout);

        void payoutCanceled(Payout payout);
    }

    /** Synchronous ledger reservation for payouts (ADR-0010). */
    public interface LedgerReservations {
        sealed interface Outcome {
            record Reserved() implements Outcome {}
            record Insufficient() implements Outcome {}
            record Frozen() implements Outcome {}
        }

        Outcome reserve(UUID payoutId, UUID merchantId, long amountMinor, String currency);

        void release(UUID payoutId);
    }

    public record BankAccount(UUID id, UUID merchantId, String currency, String last4, boolean verified) {}

    public interface BankAccounts {
        Optional<BankAccount> find(UUID merchantId, UUID bankAccountId);
    }
}
