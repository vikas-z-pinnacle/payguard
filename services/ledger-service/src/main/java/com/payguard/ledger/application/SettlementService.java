package com.payguard.ledger.application;

import com.payguard.common.db.UuidV7;
import com.payguard.ledger.application.LedgerPorts.AccountBalance;
import com.payguard.ledger.application.LedgerPorts.LedgerEvents;
import com.payguard.ledger.application.LedgerPorts.LedgerStore;
import com.payguard.ledger.application.LedgerPorts.PendingAccount;
import com.payguard.ledger.domain.Ledger.AccountType;
import com.payguard.ledger.domain.Ledger.JournalEntry;
import com.payguard.ledger.domain.PostingRules;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Daily settlement: moves each merchant's pending balance, as of a cutoff, to available.
 * The settlement id is derived from (cutoff, account), so re-running a day is a no-op, and the
 * amount is "pending as of cutoff", which already nets out earlier settlements and refunds.
 */
public class SettlementService {

    private final LedgerStore store;
    private final LedgerEvents events;
    private final PostingRules rules;
    private final TransactionTemplate tx;
    private final Clock clock;

    public SettlementService(LedgerStore store, LedgerEvents events, PostingRules rules, TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.events = events;
        this.rules = rules;
        this.tx = tx;
        this.clock = clock;
    }

    /** @return number of merchant accounts settled */
    public int settle(Instant cutoff) {
        List<PendingAccount> accounts = Objects.requireNonNull(tx.execute(s -> {
            store.systemContext();
            return store.pendingAccounts();
        }), "transaction result");
        int settled = 0;
        for (PendingAccount account : accounts) {
            Boolean done = tx.execute(s -> {
                store.systemContext();
                long amount = store.balanceAsOf(account.accountId(), cutoff);
                if (amount <= 0) return false;   // negative pending (refunds after settlement) nets against future captures
                UUID settlementId = UuidV7.derived(UuidV7.floor(cutoff), "settlement:" + account.accountId());
                JournalEntry entry = rules.settlement(account.merchantId(), settlementId, amount, account.currency(), clock.instant());
                Map<AccountType, UUID> ids = store.accountsFor(account.merchantId(), account.currency());
                if (!store.insert(entry, ids)) return false;
                events.posted(entry, ids);
                return true;
            });
            if (Boolean.TRUE.equals(done)) settled++;
        }
        return settled;
    }

    /** Merchant-facing balances (read as the merchant, RLS applies). */
    public List<AccountBalance> balances(UUID merchantId) {
        return tx.execute(s -> {
            store.merchantContext(merchantId);
            return store.balances(merchantId);
        });
    }
}
