package com.payguard.ledger.application;

import com.payguard.ledger.domain.Ledger.AccountType;
import com.payguard.ledger.domain.Ledger.JournalEntry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Ports of the ledger application layer. */
public final class LedgerPorts {

    private LedgerPorts() {}

    public record Reservation(UUID payoutId, UUID merchantId, UUID reserveEntryId, long amountMinor, String currency, String status) {}

    public record PendingAccount(UUID accountId, UUID merchantId, String currency) {}

    public record AccountBalance(AccountType type, String currency, long balanceMinor) {}

    public interface LedgerStore {
        /** RLS context for the current transaction. */
        void systemContext();

        void merchantContext(UUID merchantId);

        /** Ids of the merchant's and the platform's accounts in this currency, created on first use. */
        Map<AccountType, UUID> accountsFor(UUID merchantId, String currency);

        boolean merchantFrozen(UUID merchantId);

        /** Projection of merchant state; the newest version wins (replays and reordering are harmless). */
        void upsertMerchantStatus(UUID merchantId, String status, long version);

        /** Inserts entry + lines; false if this entry id already exists (replay). */
        boolean insert(JournalEntry entry, Map<AccountType, UUID> accounts);

        Optional<JournalEntry> find(UUID entryId);

        /** SELECT ... FOR UPDATE on one merchant account row: serialises payouts per merchant. */
        UUID lockAccount(UUID merchantId, AccountType type, String currency);

        /** Exact balance in the account's normal side (snapshot + later lines). */
        long balance(UUID accountId);

        /** Balance from lines posted at or before the cutoff. */
        long balanceAsOf(UUID accountId, Instant cutoff);

        List<PendingAccount> pendingAccounts();

        Optional<Reservation> reservation(UUID payoutId);

        void insertReservation(Reservation reservation);

        void updateReservationStatus(UUID payoutId, String status);

        List<AccountBalance> balances(UUID merchantId);
    }

    /** Port: events written to the outbox in the same transaction as the posting. */
    public interface LedgerEvents {
        void posted(JournalEntry entry, Map<AccountType, UUID> accounts);

        void rejected(UUID merchantId, String sourceType, UUID sourceId, String postingType, String reasonCode, String detail);
    }
}
