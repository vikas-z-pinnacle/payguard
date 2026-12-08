package com.payguard.ledger.application;

import com.payguard.ledger.application.LedgerPorts.LedgerEvents;
import com.payguard.ledger.application.LedgerPorts.LedgerStore;
import com.payguard.ledger.application.LedgerPorts.Reservation;
import com.payguard.ledger.domain.Ledger.AccountType;
import com.payguard.ledger.domain.Ledger.JournalEntry;
import com.payguard.ledger.domain.PostingRules;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Payout reservations: the one strongly consistent read in the ledger (ADR-0010).
 * The merchant's available-account row is locked FOR UPDATE, so two concurrent payouts for the
 * same merchant serialise and can never both spend the same balance.
 */
public class ReservationService {

    public sealed interface Outcome {
        record Reserved(Reservation reservation, boolean created, long availableAfter) implements Outcome {}
        record InsufficientBalance(long available) implements Outcome {}
        record MerchantFrozen() implements Outcome {}
    }

    public static final class ReservationStateException extends RuntimeException {
        public ReservationStateException(String message) { super(message); }
    }

    private final LedgerStore store;
    private final LedgerEvents events;
    private final PostingRules rules;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ReservationService(LedgerStore store, LedgerEvents events, PostingRules rules, TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.events = events;
        this.rules = rules;
        this.tx = tx;
        this.clock = clock;
    }

    public Outcome reserve(UUID payoutId, UUID merchantId, long amount, String currency) {
        return tx.execute(status -> {
            store.systemContext();
            Optional<Reservation> existing = store.reservation(payoutId);
            if (existing.isPresent()) return new Outcome.Reserved(existing.get(), false, -1);
            if (store.merchantFrozen(merchantId)) return new Outcome.MerchantFrozen();

            Map<AccountType, UUID> accounts = store.accountsFor(merchantId, currency);
            UUID available = store.lockAccount(merchantId, AccountType.MERCHANT_AVAILABLE, currency);
            // Re-check after acquiring the lock: a concurrent call for the same payout may have won.
            existing = store.reservation(payoutId);
            if (existing.isPresent()) return new Outcome.Reserved(existing.get(), false, -1);

            long balance = store.balance(available);
            if (balance < amount) return new Outcome.InsufficientBalance(balance);

            JournalEntry entry = rules.payoutReserve(merchantId, payoutId, amount, currency, clock.instant());
            store.insert(entry, accounts);
            events.posted(entry, accounts);
            Reservation reservation = new Reservation(payoutId, merchantId, entry.id(), amount, currency, "RESERVED");
            store.insertReservation(reservation);
            return new Outcome.Reserved(reservation, true, balance - amount);
        });
    }

    /** Payout canceled or failed: reserved -> available. Idempotent. */
    public Reservation release(UUID payoutId) {
        return transition(payoutId, "RELEASED", (r, accounts) ->
                rules.payoutRelease(r.merchantId(), payoutId, r.amountMinor(), r.currency(), clock.instant()));
    }

    /** Payout sent to the bank: reserved -> payouts in transit. Idempotent. */
    public Reservation settle(UUID payoutId) {
        return transition(payoutId, "SETTLED", (r, accounts) ->
                rules.payoutSettle(r.merchantId(), payoutId, r.amountMinor(), r.currency(), clock.instant()));
    }

    private interface EntryFactory {
        JournalEntry build(Reservation r, Map<AccountType, UUID> accounts);
    }

    private Reservation transition(UUID payoutId, String target, EntryFactory factory) {
        return tx.execute(status -> {
            store.systemContext();
            Reservation r = store.reservation(payoutId).orElseThrow(() -> new java.util.NoSuchElementException("No reservation " + payoutId));
            if (r.status().equals(target)) return r;
            if (!r.status().equals("RESERVED")) {
                throw new ReservationStateException("Reservation is " + r.status() + "; cannot move to " + target);
            }
            Map<AccountType, UUID> accounts = store.accountsFor(r.merchantId(), r.currency());
            store.lockAccount(r.merchantId(), AccountType.MERCHANT_AVAILABLE, r.currency());
            JournalEntry entry = factory.build(r, accounts);
            if (store.insert(entry, accounts)) events.posted(entry, accounts);
            store.updateReservationStatus(payoutId, target);
            return new Reservation(r.payoutId(), r.merchantId(), r.reserveEntryId(), r.amountMinor(), r.currency(), target);
        });
    }
}
