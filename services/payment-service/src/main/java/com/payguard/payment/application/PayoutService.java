package com.payguard.payment.application;

import com.payguard.common.db.UuidV7;
import com.payguard.payment.application.PaymentPorts.BankAccount;
import com.payguard.payment.application.PaymentPorts.BankAccounts;
import com.payguard.payment.application.PaymentPorts.IdempotencyRecord;
import com.payguard.payment.application.PaymentPorts.LedgerReservations;
import com.payguard.payment.application.PaymentPorts.PaymentEventsOutbox;
import com.payguard.payment.application.PaymentPorts.PaymentStore;
import com.payguard.payment.domain.PaymentTypes.DomainException;
import com.payguard.payment.domain.PaymentTypes.MerchantConfig;
import com.payguard.payment.domain.RefundAndPayout.Payout;
import com.payguard.payment.domain.RefundAndPayout.PayoutStatus;
import java.time.Clock;
import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Payouts: idempotency key first (it names the payout id), then the ledger reservation
 * (strongly consistent, idempotent by payout id), then the payout row + event. A crash between
 * steps is resumed by the merchant's retry with the same key; nothing is reserved twice.
 */
public class PayoutService {

    private final PaymentStore store;
    private final LedgerReservations ledger;
    private final BankAccounts bankAccounts;
    private final PaymentEventsOutbox outbox;
    private final TransactionTemplate tx;
    private final Clock clock;

    public PayoutService(PaymentStore store, LedgerReservations ledger, BankAccounts bankAccounts, PaymentEventsOutbox outbox,
            TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.ledger = ledger;
        this.bankAccounts = bankAccounts;
        this.outbox = outbox;
        this.tx = tx;
        this.clock = clock;
    }

    public Payout create(UUID merchantId, long amount, String currency, UUID bankAccountId, String description, String key,
            byte[] fingerprint) {
        MerchantConfig merchant = inMerchant(merchantId, () -> store.merchantConfig(merchantId))
                .orElseThrow(() -> new DomainException("merchant_not_active", "Unknown merchant."));
        if (!merchant.payoutsEnabled()) throw new DomainException("payouts_disabled", "Payouts are not enabled for this account.");
        BankAccount account = bankAccounts.find(merchantId, bankAccountId)
                .filter(a -> a.verified() && a.currency().equals(currency))
                .orElseThrow(() -> new DomainException("bank_account_invalid", "Unknown, unverified or wrong-currency bank account."));

        // 1. The key names the payout id. An existing key = a retry: resume or replay.
        UUID payoutId = inMerchant(merchantId, () -> {
            Optional<IdempotencyRecord> existing = store.findIdempotencyKey(merchantId, key);
            if (existing.isPresent()) {
                IdempotencyRecord r = existing.get();
                if (!"payout".equals(r.resourceType()) || !Arrays.equals(r.fingerprint(), fingerprint)) {
                    throw new CreatePaymentService.IdempotencyConflict(false);
                }
                return r.resourceId();
            }
            UUID id = UuidV7.generate(clock);
            store.insertIdempotencyKey(new IdempotencyRecord(merchantId, key, fingerprint, "payout", id));
            return id;
        });
        Optional<Payout> done = inMerchant(merchantId, () -> store.findPayout(payoutId));
        if (done.isPresent()) return done.get();

        // 2. Reserve funds in the ledger (idempotent by payout id).
        switch (ledger.reserve(payoutId, merchantId, amount, currency)) {
            case LedgerReservations.Outcome.Insufficient x ->
                    throw new DomainException("insufficient_balance", "Available balance is lower than the payout amount.");
            case LedgerReservations.Outcome.Frozen x -> throw new DomainException("merchant_frozen", "Funds are frozen.");
            case LedgerReservations.Outcome.Reserved x -> { }
        }

        // 3. Record the payout and its event.
        Payout payout = new Payout(payoutId, merchantId, key, amount, currency, bankAccountId, account.last4(), PayoutStatus.PENDING,
                description, clock.instant(), 0);
        return inMerchant(merchantId, () -> {
            Optional<Payout> raced = store.findPayout(payoutId);
            if (raced.isPresent()) return raced.get();
            store.insertPayout(payout);
            outbox.payoutRequested(payout);
            return payout;
        });
    }

    public Payout get(UUID merchantId, UUID payoutId) {
        return inMerchant(merchantId, () -> store.findPayout(payoutId)).orElseThrow(() -> new NoSuchElementException("payout"));
    }

    /** Release the reservation first (idempotent), then record the cancellation. */
    public Payout cancel(UUID merchantId, UUID payoutId) {
        Payout current = get(merchantId, payoutId);
        if (current.status() == PayoutStatus.CANCELED) return current;
        Payout canceled = current.canceled();
        ledger.release(payoutId);
        return inMerchant(merchantId, () -> {
            store.updatePayout(canceled);
            outbox.payoutCanceled(canceled);
            return canceled;
        });
    }

    private <T> T inMerchant(UUID merchantId, java.util.function.Supplier<T> work) {
        return tx.execute(s -> {
            store.merchantContext(merchantId);
            return work.get();
        });
    }
}
