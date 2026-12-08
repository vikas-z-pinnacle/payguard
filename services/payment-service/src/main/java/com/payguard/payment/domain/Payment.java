package com.payguard.payment.domain;

import static com.payguard.payment.domain.PaymentTypes.Status.AUTHORIZED;
import static com.payguard.payment.domain.PaymentTypes.Status.AUTHORIZING;
import static com.payguard.payment.domain.PaymentTypes.Status.CANCELED;
import static com.payguard.payment.domain.PaymentTypes.Status.CAPTURED;
import static com.payguard.payment.domain.PaymentTypes.Status.DECLINED;
import static com.payguard.payment.domain.PaymentTypes.Status.FAILED;
import static com.payguard.payment.domain.PaymentTypes.Status.PARTIALLY_REFUNDED;
import static com.payguard.payment.domain.PaymentTypes.Status.REFUNDED;
import static com.payguard.payment.domain.PaymentTypes.Status.REQUIRES_REVIEW;
import static com.payguard.payment.domain.PaymentTypes.Status.REVERSED;

import com.payguard.payment.domain.PaymentTypes.AcquirerResult;
import com.payguard.payment.domain.PaymentTypes.CaptureMethod;
import com.payguard.payment.domain.PaymentTypes.Card;
import com.payguard.payment.domain.PaymentTypes.DomainException;
import com.payguard.payment.domain.PaymentTypes.FraudDecision;
import com.payguard.payment.domain.PaymentTypes.FraudOutcome;
import com.payguard.payment.domain.PaymentTypes.PaymentEvent;
import com.payguard.payment.domain.PaymentTypes.Shopper;
import com.payguard.payment.domain.PaymentTypes.Status;
import com.payguard.payment.domain.PaymentTypes.Transition;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Payment aggregate: the state machine of docs/04-payment-state-machine.md. Every change is
 * checked against the allowed transitions and the amount invariants, records a Transition
 * (status history) and the domain events the outbox will publish. Persistence uses optimistic
 * locking on {@code version}.
 */
public final class Payment {

    private static final Map<Status, Set<Status>> ALLOWED = Map.of(
            AUTHORIZING, EnumSet.of(AUTHORIZED, CAPTURED, REQUIRES_REVIEW, DECLINED, FAILED),
            REQUIRES_REVIEW, EnumSet.of(AUTHORIZED, CAPTURED, CANCELED),
            AUTHORIZED, EnumSet.of(CAPTURED, CANCELED),
            CAPTURED, EnumSet.of(PARTIALLY_REFUNDED, REFUNDED, REVERSED),
            PARTIALLY_REFUNDED, EnumSet.of(PARTIALLY_REFUNDED, REFUNDED, CAPTURED, REVERSED),
            REFUNDED, EnumSet.of(PARTIALLY_REFUNDED, CAPTURED),        // only when a refund fails and is released
            DECLINED, EnumSet.noneOf(Status.class),
            FAILED, EnumSet.noneOf(Status.class),
            CANCELED, EnumSet.noneOf(Status.class),
            REVERSED, EnumSet.noneOf(Status.class));

    /** Immutable facts fixed at creation. */
    public record Details(UUID id, UUID merchantId, String idempotencyKey, CaptureMethod captureMethod, long amountMinor,
            String currency, Card card, Shopper shopper, String description, String statementDescriptor,
            Map<String, String> metadata, Instant createdAt) {}

    private final Details details;
    private Status status;
    private long capturedMinor;
    private long refundedMinor;
    private FraudOutcome fraud;
    private String acquirerReference;
    private String declineCode;
    private String failureCode;
    private String cancelReason;
    private Instant updatedAt;
    private Instant authorizedAt;
    private Instant capturedAt;
    private Instant canceledAt;
    private int version;
    private final List<PaymentEvent> pendingEvents = new ArrayList<>();
    private final List<Transition> transitions = new ArrayList<>();

    private Payment(Details details, Status status, FraudOutcome fraud, Instant now) {
        this.details = details;
        this.status = status;
        this.fraud = fraud;
        this.updatedAt = now;
        if (details.amountMinor() <= 0) throw new IllegalArgumentException("amount must be positive");
    }

    /** Fraud approved (or reviewed): write-ahead record before calling the acquirer (ADR-0003). */
    public static Payment startAuthorization(Details d, FraudOutcome fraud) {
        Payment p = new Payment(d, AUTHORIZING, fraud, d.createdAt());
        p.transitions.add(new Transition(null, AUTHORIZING, "created"));
        return p;
    }

    /** Fraud declined: terminal immediately, no acquirer call, no money moved. */
    public static Payment declinedByFraud(Details d, FraudOutcome fraud, String code) {
        Payment p = new Payment(d, DECLINED, fraud, d.createdAt());
        p.declineCode = code;
        p.transitions.add(new Transition(null, DECLINED, code));
        p.pendingEvents.add(new PaymentEvent.Declined(true, code));
        return p;
    }

    /** Rehydrate from storage (no events, no transitions). */
    public static Payment restore(Details d, Status status, long captured, long refunded, FraudOutcome fraud, String acquirerReference,
            String declineCode, String failureCode, String cancelReason, Instant updatedAt, Instant authorizedAt, Instant capturedAt,
            Instant canceledAt, int version) {
        Payment p = new Payment(d, status, fraud, updatedAt);
        p.capturedMinor = captured;
        p.refundedMinor = refunded;
        p.acquirerReference = acquirerReference;
        p.declineCode = declineCode;
        p.failureCode = failureCode;
        p.cancelReason = cancelReason;
        p.authorizedAt = authorizedAt;
        p.capturedAt = capturedAt;
        p.canceledAt = canceledAt;
        p.version = version;
        return p;
    }

    /** Apply the acquirer's answer to the write-ahead record. UNKNOWN leaves it AUTHORIZING for recovery. */
    public void applyAuthorization(AcquirerResult result, Instant now) {
        requireStatus(AUTHORIZING);
        switch (result) {
            case AcquirerResult.Approved a -> {
                acquirerReference = a.reference();
                authorizedAt = now;
                if (fraud != null && fraud.decision() == FraudDecision.REVIEW) {
                    move(REQUIRES_REVIEW, "fraud_review", now);
                    pendingEvents.add(new PaymentEvent.RequiresReview());
                } else if (details.captureMethod() == CaptureMethod.AUTOMATIC) {
                    pendingEvents.add(new PaymentEvent.Authorized());
                    captureAmount(details.amountMinor(), now);
                } else {
                    move(AUTHORIZED, "acquirer_approved", now);
                    pendingEvents.add(new PaymentEvent.Authorized());
                }
            }
            case AcquirerResult.Declined d -> {
                declineCode = d.code();
                move(DECLINED, d.code(), now);
                pendingEvents.add(new PaymentEvent.Declined(false, d.code()));
            }
            case AcquirerResult.Failed f -> {
                failureCode = f.code();
                move(FAILED, f.code(), now);
                pendingEvents.add(new PaymentEvent.Failed(f.code()));
            }
            case AcquirerResult.Unknown u -> { /* stays AUTHORIZING; recovery job resolves it */ }
        }
    }

    /** Merchant capture (manual capture). Partial capture releases the remainder. */
    public void capture(long amountMinor, Instant now) {
        requireStatus(AUTHORIZED);
        if (amountMinor <= 0 || amountMinor > details.amountMinor()) {
            throw new DomainException("amount_exceeds_authorized", "Capture amount must be between 1 and the authorized amount.");
        }
        captureAmount(amountMinor, now);
    }

    /** Ops approved a payment under review. */
    public void approveReview(Instant now) {
        requireStatus(REQUIRES_REVIEW);
        pendingEvents.add(new PaymentEvent.Authorized());
        if (details.captureMethod() == CaptureMethod.AUTOMATIC) captureAmount(details.amountMinor(), now);
        else move(AUTHORIZED, "review_approved", now);
    }

    public void cancel(String reason, Instant now) {
        if (status != AUTHORIZED && status != REQUIRES_REVIEW) {
            throw new DomainException("payment_not_cancelable", "Only authorized, uncaptured payments can be canceled.");
        }
        cancelReason = reason;
        canceledAt = now;
        move(CANCELED, reason, now);
        pendingEvents.add(new PaymentEvent.Canceled(reason));
    }

    public long refundableMinor() {
        return capturedMinor - refundedMinor;
    }

    /** Reserve a refund amount at creation, so concurrent refunds can never exceed the captured amount. */
    public void reserveRefund(long amountMinor, Instant now) {
        if (status != CAPTURED && status != PARTIALLY_REFUNDED) {
            throw new DomainException("payment_not_refundable", "Only captured payments can be refunded.");
        }
        if (amountMinor <= 0 || amountMinor > refundableMinor()) {
            throw new DomainException("amount_exceeds_refundable", "Refund amount exceeds the refundable amount (" + refundableMinor() + ").");
        }
        refundedMinor += amountMinor;
        move(refundedMinor == capturedMinor ? REFUNDED : PARTIALLY_REFUNDED, "refund", now);
    }

    public void refundSucceeded(UUID refundId, long amountMinor, String reason) {
        pendingEvents.add(new PaymentEvent.RefundSucceeded(refundId, amountMinor, reason));
    }

    /** The acquirer rejected a reserved refund: give the amount back. */
    public void refundFailed(UUID refundId, long amountMinor, String code, Instant now) {
        refundedMinor -= amountMinor;
        move(refundedMinor == 0 ? CAPTURED : PARTIALLY_REFUNDED, "refund_failed", now);
        pendingEvents.add(new PaymentEvent.RefundFailed(refundId, amountMinor, code));
    }

    /** Compensation after LedgerPostingRejected: refunded at the acquirer, payment terminal. */
    public void reverse(String reason, Instant now) {
        if (status != CAPTURED && status != PARTIALLY_REFUNDED) {
            throw new DomainException("payment_not_reversible", "Only captured payments can be reversed.");
        }
        long amount = refundableMinor();
        move(REVERSED, reason, now);
        pendingEvents.add(new PaymentEvent.Reversed(reason, amount));
    }

    private void captureAmount(long amount, Instant now) {
        capturedMinor = amount;
        capturedAt = now;
        move(CAPTURED, "captured", now);
        pendingEvents.add(new PaymentEvent.Captured(amount));
    }

    private void move(Status target, String reason, Instant now) {
        if (!ALLOWED.get(status).contains(target)) {
            throw new DomainException("invalid_state_transition", "Payment cannot go from " + status + " to " + target + ".");
        }
        transitions.add(new Transition(status, target, reason));
        status = target;
        updatedAt = now;
    }

    private void requireStatus(Status expected) {
        if (status != expected) {
            throw new DomainException("payment_" + expected.name().toLowerCase() + "_required",
                    "Payment is " + status.name().toLowerCase() + ", expected " + expected.name().toLowerCase() + ".");
        }
    }

    /** Called by the store after a successful optimistic update (version = version + 1 in SQL). */
    public void markSaved() {
        version++;
    }

    /** Events produced since the last call; the caller writes them to the outbox in the same transaction. */
    public List<PaymentEvent> drainEvents() {
        List<PaymentEvent> events = List.copyOf(pendingEvents);
        pendingEvents.clear();
        return events;
    }

    public List<Transition> drainTransitions() {
        List<Transition> t = List.copyOf(transitions);
        transitions.clear();
        return t;
    }

    public Details details() { return details; }
    public UUID id() { return details.id(); }
    public UUID merchantId() { return details.merchantId(); }
    public Status status() { return status; }
    public long capturedMinor() { return capturedMinor; }
    public long refundedMinor() { return refundedMinor; }
    public FraudOutcome fraud() { return fraud; }
    public String acquirerReference() { return acquirerReference; }
    public String declineCode() { return declineCode; }
    public String failureCode() { return failureCode; }
    public String cancelReason() { return cancelReason; }
    public Instant updatedAt() { return updatedAt; }
    public Instant authorizedAt() { return authorizedAt; }
    public Instant capturedAt() { return capturedAt; }
    public Instant canceledAt() { return canceledAt; }
    public int version() { return version; }
}
