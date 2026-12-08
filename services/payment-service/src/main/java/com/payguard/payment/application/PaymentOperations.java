package com.payguard.payment.application;

import com.payguard.common.db.UuidV7;
import com.payguard.payment.application.PaymentPorts.Acquirer;
import com.payguard.payment.application.PaymentPorts.ConcurrentUpdateException;
import com.payguard.payment.application.PaymentPorts.IdempotencyRecord;
import com.payguard.payment.application.PaymentPorts.PaymentEventsOutbox;
import com.payguard.payment.application.PaymentPorts.PaymentStore;
import com.payguard.payment.domain.Payment;
import com.payguard.payment.domain.PaymentTypes.AcquirerResult;
import com.payguard.payment.domain.PaymentTypes.DomainException;
import com.payguard.payment.domain.PaymentTypes.MerchantConfig;
import com.payguard.payment.domain.PaymentTypes.Status;
import com.payguard.payment.domain.RefundAndPayout.Refund;
import com.payguard.payment.domain.RefundAndPayout.RefundStatus;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Everything after creation: reads, capture, cancel, refunds, recovery of AUTHORIZING payments
 * and compensation after a ledger rejection. Follow-up operations are idempotent through the
 * database idempotency_keys table (they are low volume, so no Redis fast path).
 */
public class PaymentOperations {

    private static final Logger log = LoggerFactory.getLogger(PaymentOperations.class);

    private final PaymentStore store;
    private final Acquirer acquirer;
    private final PaymentEventsOutbox outbox;
    private final CreatePaymentService creation;
    private final TransactionTemplate tx;
    private final Clock clock;

    public PaymentOperations(PaymentStore store, Acquirer acquirer, PaymentEventsOutbox outbox, CreatePaymentService creation,
            TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.acquirer = acquirer;
        this.outbox = outbox;
        this.creation = creation;
        this.tx = tx;
        this.clock = clock;
    }

    public Payment get(UUID merchantId, UUID paymentId) {
        return inMerchant(merchantId, () -> store.find(paymentId)).orElseThrow(() -> new NoSuchElementException("payment"));
    }

    public List<Payment> list(UUID merchantId, UUID beforeId, int limit) {
        return inMerchant(merchantId, () -> store.list(merchantId, beforeId, limit));
    }

    public Payment capture(UUID merchantId, UUID paymentId, Long amount, String key, byte[] fingerprint) {
        Optional<UUID> replay = replay(merchantId, key, fingerprint, "capture");
        if (replay.isPresent()) return get(merchantId, replay.get());

        Payment current = get(merchantId, paymentId);
        if (current.status() == Status.CAPTURED) return current;               // concurrent capture already won
        if (current.status() != Status.AUTHORIZED) {
            throw new DomainException("payment_not_capturable", "Only authorized payments can be captured (status: "
                    + current.status().name().toLowerCase() + ").");
        }
        long amt = amount == null ? current.details().amountMinor() : amount;
        if (amt <= 0 || amt > current.details().amountMinor()) {
            throw new DomainException("amount_exceeds_authorized", "Capture amount must be between 1 and the authorized amount.");
        }
        AcquirerResult result = acquirer.capture(paymentId, amt);
        if (!(result instanceof AcquirerResult.Approved)) {
            throw new DomainException("capture_failed", "The acquirer did not confirm the capture. Retry with the same Idempotency-Key.");
        }
        return mutate(merchantId, paymentId, key, fingerprint, "capture", p -> p.capture(amt, clock.instant()), Status.CAPTURED);
    }

    public Payment cancel(UUID merchantId, UUID paymentId, String reason, String key, byte[] fingerprint) {
        Optional<UUID> replay = replay(merchantId, key, fingerprint, "cancel");
        if (replay.isPresent()) return get(merchantId, replay.get());

        Payment current = get(merchantId, paymentId);
        if (current.status() == Status.CANCELED) return current;
        if (current.status() != Status.AUTHORIZED && current.status() != Status.REQUIRES_REVIEW) {
            throw new DomainException("payment_not_cancelable", "Only authorized, uncaptured payments can be canceled.");
        }
        AcquirerResult result = acquirer.voidAuthorization(paymentId);
        if (!(result instanceof AcquirerResult.Approved)) {
            throw new DomainException("cancel_failed", "The acquirer did not confirm the void. Retry with the same Idempotency-Key.");
        }
        String r = reason == null ? "requested_by_customer" : reason;
        return mutate(merchantId, paymentId, key, fingerprint, "cancel", p -> p.cancel(r, clock.instant()), Status.CANCELED);
    }

    public Refund refund(UUID merchantId, UUID paymentId, Long amount, String reason, String key, byte[] fingerprint) {
        Optional<UUID> replay = replay(merchantId, key, fingerprint, "refund");
        if (replay.isPresent()) {
            return inMerchant(merchantId, () -> store.findRefund(replay.get())).orElseThrow();
        }

        // 1. Reserve the amount on the payment (version-checked) + PENDING refund + key, one transaction.
        UUID refundId = UuidV7.generate(clock);
        Refund pending = retryOnConflict(() -> tx.execute(s -> {
            store.merchantContext(merchantId);
            Payment p = store.find(paymentId).orElseThrow(() -> new NoSuchElementException("payment"));
            long amt = amount == null ? p.refundableMinor() : amount;
            p.reserveRefund(amt, clock.instant());
            store.update(p);
            Refund refund = new Refund(refundId, paymentId, merchantId, key, amt, p.details().currency(), RefundStatus.PENDING,
                    reason, null, clock.instant());
            store.insertRefund(refund);
            if (!store.insertIdempotencyKey(new IdempotencyRecord(merchantId, key, fingerprint, "refund", refundId))) {
                throw new DuplicateKeyException("refund idempotency key");
            }
            return refund;
        }));

        // 2. Acquirer, outside the transaction. 3. Record the outcome + events.
        AcquirerResult result;
        try {
            result = acquirer.refund(refundId, paymentId, pending.amountMinor());
        } catch (RuntimeException e) {
            log.warn("Refund {} outcome unknown ({}); stays PENDING for reconciliation", refundId, e.toString());
            return pending;
        }
        return tx.execute(s -> {
            store.merchantContext(merchantId);
            Payment p = store.find(paymentId).orElseThrow();
            Refund done;
            if (result instanceof AcquirerResult.Approved) {
                done = pending.succeeded();
                p.refundSucceeded(refundId, pending.amountMinor(), reason);
            } else {
                String code = result instanceof AcquirerResult.Declined d ? d.code() : "refund_failed";
                done = pending.failed(code);
                p.refundFailed(refundId, pending.amountMinor(), code, clock.instant());
                store.update(p);
            }
            store.updateRefund(done);
            outbox.paymentEvents(p, p.drainEvents());
            return done;
        });
    }

    /** Resolve payments stuck AUTHORIZING (process died or the acquirer timed out) by asking the acquirer. */
    public int recoverStaleAuthorizations(Duration olderThan, int limit) {
        List<Payment> stale = Objects.requireNonNull(tx.execute(s -> {
            store.systemContext();
            return store.staleAuthorizing(olderThan, limit);
        }), "transaction result");
        int resolved = 0;
        for (Payment p : stale) {
            AcquirerResult outcome = acquirer.status(p.id());
            if (outcome instanceof AcquirerResult.Unknown) continue;
            try {
                creation.finish(p, outcome);
                resolved++;
            } catch (ConcurrentUpdateException e) {
                log.info("Payment {} resolved concurrently", p.id());
            }
        }
        return resolved;
    }

    /** LedgerPostingRejected -> refund at the acquirer, payment REVERSED (ADR-0003). Idempotent. */
    public void compensateLedgerRejection(UUID paymentId, String reasonCode) {
        Payment p = tx.execute(s -> {
            store.systemContext();
            return store.find(paymentId).orElse(null);
        });
        if (p == null || (p.status() != Status.CAPTURED && p.status() != Status.PARTIALLY_REFUNDED)) {
            log.info("No compensation needed for {} (status {})", paymentId, p == null ? "missing" : p.status());
            return;
        }
        UUID compensationId = UuidV7.derived(paymentId, "reversal");
        AcquirerResult result = acquirer.refund(compensationId, paymentId, p.refundableMinor());
        if (!(result instanceof AcquirerResult.Approved)) {
            throw new IllegalStateException("Compensation refund not confirmed for " + paymentId + "; will be retried");
        }
        tx.executeWithoutResult(s -> {
            store.merchantContext(p.merchantId());
            Payment fresh = store.find(paymentId).orElseThrow();
            if (fresh.status() == Status.REVERSED) return;
            fresh.reverse("ledger_rejected:" + reasonCode, clock.instant());
            store.update(fresh);
            outbox.paymentEvents(fresh, fresh.drainEvents());
        });
    }

    public void upsertMerchantConfig(MerchantConfig config, long version) {
        tx.executeWithoutResult(s -> {
            store.systemContext();
            store.upsertMerchantConfig(config, version);
        });
    }

    private interface Mutation {
        void apply(Payment p);
    }

    private Payment mutate(UUID merchantId, UUID paymentId, String key, byte[] fingerprint, String type, Mutation m, Status target) {
        try {
            return tx.execute(s -> {
                store.merchantContext(merchantId);
                Payment p = store.find(paymentId).orElseThrow(() -> new NoSuchElementException("payment"));
                m.apply(p);
                store.update(p);
                outbox.paymentEvents(p, p.drainEvents());
                if (!store.insertIdempotencyKey(new IdempotencyRecord(merchantId, key, fingerprint, type, paymentId))) {
                    throw new DuplicateKeyException(type + " idempotency key");
                }
                return p;
            });
        } catch (ConcurrentUpdateException | DuplicateKeyException e) {
            Payment now = get(merchantId, paymentId);       // a concurrent request with the same intent won
            if (now.status() == target) return now;
            throw e;
        }
    }

    private Optional<UUID> replay(UUID merchantId, String key, byte[] fingerprint, String type) {
        return inMerchant(merchantId, () -> store.findIdempotencyKey(merchantId, key)).map(r -> {
            if (!type.equals(r.resourceType()) || !Arrays.equals(r.fingerprint(), fingerprint)) {
                throw new CreatePaymentService.IdempotencyConflict(false);
            }
            return r.resourceId();
        });
    }

    private <T> T inMerchant(UUID merchantId, Supplier<T> work) {
        return tx.execute(s -> {
            store.merchantContext(merchantId);
            return work.get();
        });
    }

    private static <T> T retryOnConflict(Supplier<T> work) {
        try {
            return work.get();
        } catch (ConcurrentUpdateException e) {
            return work.get();
        }
    }
}
