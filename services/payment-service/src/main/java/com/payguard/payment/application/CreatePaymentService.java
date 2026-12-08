package com.payguard.payment.application;

import com.payguard.payment.application.PaymentPorts.Acquirer;
import com.payguard.payment.application.PaymentPorts.CardMetadataVerifier;
import com.payguard.payment.application.PaymentPorts.FraudScoring;
import com.payguard.payment.application.PaymentPorts.FraudUnavailableException;
import com.payguard.payment.application.PaymentPorts.IdempotencyCache;
import com.payguard.payment.application.PaymentPorts.IdempotencyCache.Claim;
import com.payguard.payment.application.PaymentPorts.IdempotencyRecord;
import com.payguard.payment.application.PaymentPorts.PaymentEventsOutbox;
import com.payguard.payment.application.PaymentPorts.PaymentStore;
import com.payguard.payment.domain.FallbackPolicy;
import com.payguard.payment.domain.Payment;
import com.payguard.payment.domain.PaymentTypes.AcquirerResult;
import com.payguard.payment.domain.PaymentTypes.CaptureMethod;
import com.payguard.payment.domain.PaymentTypes.Card;
import com.payguard.payment.domain.PaymentTypes.DomainException;
import com.payguard.payment.domain.PaymentTypes.FraudDecision;
import com.payguard.payment.domain.PaymentTypes.FraudOutcome;
import com.payguard.payment.domain.PaymentTypes.MerchantConfig;
import com.payguard.payment.domain.PaymentTypes.MerchantStatus;
import com.payguard.payment.domain.PaymentTypes.Shopper;
import com.payguard.common.db.UuidV7;
import java.time.Clock;
import java.util.Objects;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * POST /v1/payments, the orchestrated part of the saga (ADR-0003):
 * idempotency claim -> card metadata -> fraud (or fallback) -> write-ahead AUTHORIZING row ->
 * acquirer -> final state + outbox events. Ledger, webhooks and analytics react to the events.
 */
public class CreatePaymentService {

    private static final Logger log = LoggerFactory.getLogger(CreatePaymentService.class);

    public record Command(UUID merchantId, String idempotencyKey, byte[] fingerprint, long amountMinor, String currency,
            CaptureMethod captureMethod, String cardToken, String cardMetadata, Shopper shopper, String description,
            String statementDescriptor, Map<String, String> metadata) {}

    /** The payment and whether this response replays an earlier request. */
    public record Result(Payment payment, boolean replayed) {}

    public static final class IdempotencyConflict extends RuntimeException {
        public final boolean inProgress;

        public IdempotencyConflict(boolean inProgress) {
            super(inProgress ? "request_in_progress" : "idempotency_key_reused");
            this.inProgress = inProgress;
        }
    }

    private final PaymentStore store;
    private final IdempotencyCache cache;
    private final CardMetadataVerifier cards;
    private final FraudScoring fraud;
    private final Acquirer acquirer;
    private final PaymentEventsOutbox outbox;
    private final TransactionTemplate tx;
    private final Clock clock;

    public CreatePaymentService(PaymentStore store, IdempotencyCache cache, CardMetadataVerifier cards, FraudScoring fraud,
            Acquirer acquirer, PaymentEventsOutbox outbox, TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.cache = cache;
        this.cards = cards;
        this.fraud = fraud;
        this.acquirer = acquirer;
        this.outbox = outbox;
        this.tx = tx;
        this.clock = clock;
    }

    public Result create(Command c) {
        String fpHex = HexFormat.of().formatHex(c.fingerprint());

        // 1. Fast-path idempotency (Redis). Unavailable -> continue: the database is the guarantee.
        Claim claim = cache.claim(c.merchantId(), c.idempotencyKey(), fpHex);
        switch (claim) {
            case Claim.InProgress x -> throw new IdempotencyConflict(true);
            case Claim.Mismatch x -> throw new IdempotencyConflict(false);
            case Claim.Completed done -> {
                return new Result(load(c.merchantId(), done.resourceId()), true);
            }
            case Claim.Claimed x -> { }
            case Claim.Unavailable x -> log.warn("Idempotency cache unavailable; relying on the database");
        }

        try {
            Result result = createClaimed(c);
            cache.complete(c.merchantId(), c.idempotencyKey(), fpHex, "payment", result.payment().id(), 201);
            return result;
        } catch (RuntimeException e) {
            // Nothing was written yet (failure before the write-ahead commit): free the key for a retry.
            if (!(e instanceof WriteAheadCommitted)) cache.release(c.merchantId(), c.idempotencyKey(), fpHex);
            throw e instanceof WriteAheadCommitted w ? w.cause : e;
        }
    }

    private Result createClaimed(Command c) {
        MerchantConfig merchant = Objects.requireNonNull(tx.execute(s -> {
            store.merchantContext(c.merchantId());
            return store.merchantConfig(c.merchantId());
        }), "transaction result").filter(m -> m.status() == MerchantStatus.ACTIVE)
                .orElseThrow(() -> new DomainException("merchant_not_active", "This merchant account cannot accept payments."));

        Card card = cards.verify(c.cardToken(), c.cardMetadata());
        UUID paymentId = UuidV7.generate(clock);

        FraudOutcome risk;
        try {
            risk = fraud.score(paymentId, c.merchantId(), c.amountMinor(), c.currency(), card, c.shopper(), merchant);
        } catch (FraudUnavailableException e) {
            log.warn("Fraud scoring unavailable for {}: {}; applying fallback policy {}", paymentId, e.getMessage(), merchant.fallbackMode());
            risk = FallbackPolicy.decide(merchant, c.amountMinor());
        }

        Payment.Details details = new Payment.Details(paymentId, c.merchantId(), c.idempotencyKey(), c.captureMethod(),
                c.amountMinor(), c.currency(), card, c.shopper(), c.description(), c.statementDescriptor(),
                c.metadata() == null ? Map.of() : c.metadata(), clock.instant());

        if (risk.decision() == FraudDecision.DECLINE) {
            String code = risk.unscored() ? FallbackPolicy.RISK_UNAVAILABLE : "fraud_declined";
            Payment declined = Payment.declinedByFraud(details, risk, code);
            Optional<Result> replay = persistNew(c, declined, true);
            return replay.orElse(new Result(declined, false));
        }

        // 2. Write-ahead record + idempotency key, committed BEFORE any money moves.
        Payment payment = Payment.startAuthorization(details, risk);
        Optional<Result> replay = persistNew(c, payment, false);
        if (replay.isPresent()) return replay.get();

        // 3. Acquirer (outside any transaction). From here on the key is spent: never release it.
        AcquirerResult outcome;
        try {
            boolean capture = c.captureMethod() == CaptureMethod.AUTOMATIC && risk.decision() == FraudDecision.APPROVE;
            outcome = acquirer.authorize(paymentId, card, c.amountMinor(), c.currency(), capture);
        } catch (RuntimeException e) {
            log.warn("Acquirer call for {} failed ({}); left AUTHORIZING for recovery", paymentId, e.toString());
            outcome = new AcquirerResult.Unknown();
        }

        // 4. Final state + events in one transaction.
        try {
            return new Result(finish(payment, outcome), false);
        } catch (RuntimeException e) {
            throw new WriteAheadCommitted(e);
        }
    }

    /** Apply an acquirer outcome to a persisted AUTHORIZING payment (also used by recovery). */
    Payment finish(Payment payment, AcquirerResult outcome) {
        return tx.execute(s -> {
            store.merchantContext(payment.merchantId());
            payment.applyAuthorization(outcome, clock.instant());
            if (payment.status() != com.payguard.payment.domain.PaymentTypes.Status.AUTHORIZING) {
                store.update(payment);
                outbox.paymentEvents(payment, payment.drainEvents());
            }
            return payment;
        });
    }

    /**
     * Inserts the new payment with its idempotency key. If the key already exists (Redis missed a
     * duplicate: failover, outage), returns the original instead of creating a second payment.
     */
    private Optional<Result> persistNew(Command c, Payment payment, boolean withEvents) {
        try {
            tx.executeWithoutResult(s -> {
                store.merchantContext(c.merchantId());
                if (!store.insertIdempotencyKey(new IdempotencyRecord(c.merchantId(), c.idempotencyKey(), c.fingerprint(), "payment", payment.id()))) {
                    throw new DuplicateKeyException("idempotency key exists");
                }
                store.insert(payment);
                if (withEvents) outbox.paymentEvents(payment, payment.drainEvents());
            });
            return Optional.empty();
        } catch (DuplicateKeyException e) {
            IdempotencyRecord existing = Objects.requireNonNull(tx.execute(s -> {
                store.merchantContext(c.merchantId());
                return store.findIdempotencyKey(c.merchantId(), c.idempotencyKey()).orElseThrow();
            }), "transaction result");
            if (!java.util.Arrays.equals(existing.fingerprint(), c.fingerprint()) || !"payment".equals(existing.resourceType())) {
                throw new IdempotencyConflict(false);
            }
            return Optional.of(new Result(load(c.merchantId(), existing.resourceId()), true));
        }
    }

    private Payment load(UUID merchantId, UUID paymentId) {
        return tx.execute(s -> {
            store.merchantContext(merchantId);
            return store.find(paymentId).orElseThrow(() -> new IllegalStateException("Idempotency record points to a missing payment"));
        });
    }

    /** Marks failures after the write-ahead commit: the idempotency key must stay claimed. */
    private static final class WriteAheadCommitted extends RuntimeException {
        final RuntimeException cause;

        WriteAheadCommitted(RuntimeException cause) {
            super(cause);
            this.cause = cause;
        }
    }
}
