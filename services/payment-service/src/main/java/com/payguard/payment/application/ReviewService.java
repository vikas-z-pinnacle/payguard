package com.payguard.payment.application;

import com.payguard.payment.application.PaymentPorts.Acquirer;
import com.payguard.payment.application.PaymentPorts.ConcurrentUpdateException;
import com.payguard.payment.application.PaymentPorts.PaymentEventsOutbox;
import com.payguard.payment.application.PaymentPorts.PaymentStore;
import com.payguard.payment.domain.Payment;
import com.payguard.payment.domain.PaymentTypes.AcquirerResult;
import com.payguard.payment.domain.PaymentTypes.CaptureMethod;
import com.payguard.payment.domain.PaymentTypes.DomainException;
import com.payguard.payment.domain.PaymentTypes.Status;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manual fraud review (dashboard Reviews tag). A payment fraud scored as REVIEW was authorised at
 * the acquirer and held; an ops analyst approves (capture, for automatic capture) or rejects
 * (void). Reviews not decided within 24 h are rejected automatically, so funds aren't held
 * indefinitely. A decision is accepted once: a second one gets 409.
 */
public class ReviewService {

    public static final Duration DEFAULT_AUTO_REJECT_AFTER = Duration.ofHours(24);
    private static final Logger audit = LoggerFactory.getLogger("payguard.audit");
    private static final Logger log = LoggerFactory.getLogger(ReviewService.class);

    private final PaymentStore store;
    private final Acquirer acquirer;
    private final PaymentEventsOutbox outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration autoRejectAfter;

    public ReviewService(PaymentStore store, Acquirer acquirer, PaymentEventsOutbox outbox, TransactionTemplate tx, Clock clock,
                         Duration autoRejectAfter) {
        this.autoRejectAfter = autoRejectAfter;
        this.store = store;
        this.acquirer = acquirer;
        this.outbox = outbox;
        this.tx = tx;
        this.clock = clock;
    }

    /** Oldest first (closest to auto-reject). {@code merchantId} null = all merchants. */
    public List<Payment> queue(UUID merchantId, UUID afterId, int limit) {
        return tx.execute(s -> {
            store.systemContext();
            return store.underReview(merchantId, afterId, limit);
        });
    }

    public Payment decide(UUID paymentId, boolean approve, String note, String actor) {
        if (note == null || note.length() < 5 || note.length() > 1000) {
            throw new DomainException("note_required", "A note of 5-1000 characters is required.");
        }
        Payment current = Objects.requireNonNull(tx.execute(s -> {
            store.systemContext();
            return store.find(paymentId);
        }), "transaction result").orElseThrow(() -> new NoSuchElementException("payment"));
        Payment decided = apply(current, approve, approve ? "review_approved" : "review_rejected");
        audit.info("action=review.decided actor={} payment_id={} merchant_id={} decision={} note_length={}",
                actor, paymentId, current.merchantId(), approve ? "approve" : "reject", note.length());
        return decided;
    }

    /** Called by the recovery job. */
    public int autoRejectExpired(int limit) {
        List<Payment> expired = tx.execute(s -> {
            store.systemContext();
            return store.expiredReviews(autoRejectAfter, limit);
        });
        int rejected = 0;
        for (Payment p : expired == null ? List.<Payment>of() : expired) {
            try {
                apply(p, false, "review_expired");
                rejected++;
            } catch (RuntimeException e) {
                log.warn("Auto-reject of {} failed, retried next run: {}", p.id(), e.toString());
            }
        }
        return rejected;
    }

    private Payment apply(Payment current, boolean approve, String reason) {
        requireUnderReview(current);
        // Acquirer first (outside the transaction): capture the held authorisation, or release it.
        boolean captureNow = approve && current.details().captureMethod() == CaptureMethod.AUTOMATIC;
        if (captureNow || !approve) {
            AcquirerResult r = approve ? acquirer.capture(current.id(), current.details().amountMinor()) : acquirer.voidAuthorization(current.id());
            if (!(r instanceof AcquirerResult.Approved)) {
                throw new DomainException("acquirer_unavailable", "The acquirer did not confirm; retry the decision.");
            }
        }
        try {
            return tx.execute(s -> {
                store.merchantContext(current.merchantId());
                Payment p = store.find(current.id()).orElseThrow(() -> new NoSuchElementException("payment"));
                requireUnderReview(p);
                if (approve) p.approveReview(clock.instant());
                else p.cancel(reason, clock.instant());
                store.update(p);
                outbox.paymentEvents(p, p.drainEvents());
                return p;
            });
        } catch (ConcurrentUpdateException e) {
            throw new DomainException("review_already_decided", "This payment was decided concurrently.");
        }
    }

    private static void requireUnderReview(Payment p) {
        if (p.status() != Status.REQUIRES_REVIEW) {
            throw new DomainException("review_already_decided", "The payment is no longer under review (status: "
                    + p.status().name().toLowerCase() + ").");
        }
    }
}
