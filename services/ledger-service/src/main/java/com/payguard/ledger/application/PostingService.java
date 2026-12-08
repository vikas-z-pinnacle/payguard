package com.payguard.ledger.application;

import com.payguard.ledger.application.LedgerPorts.LedgerEvents;
import com.payguard.ledger.application.LedgerPorts.LedgerStore;
import com.payguard.ledger.domain.Ledger.AccountType;
import com.payguard.ledger.domain.Ledger.JournalEntry;
import com.payguard.ledger.domain.Ledger.PostingType;
import com.payguard.ledger.domain.PostingRules;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Turns payment events into journal entries, a whole consumer batch per transaction.
 * Idempotent: replayed events derive the same entry id and are skipped (ADR-0022 §3).
 */
public class PostingService {

    private static final Logger log = LoggerFactory.getLogger(PostingService.class);

    public enum Kind { CAPTURED, REFUNDED, REVERSED }

    /** A payment event, already translated from Avro by the inbound adapter. */
    public record PaymentEvent(Kind kind, UUID merchantId, UUID paymentId, UUID refundId, long amountMinor, String currency,
            Instant occurredAt) {}

    public record BatchResult(int posted, int replayed, int rejected, int ignored) {}

    private final LedgerStore store;
    private final LedgerEvents events;
    private final PostingRules rules;
    private final TransactionTemplate tx;

    public PostingService(LedgerStore store, LedgerEvents events, PostingRules rules, TransactionTemplate tx) {
        this.store = store;
        this.events = events;
        this.rules = rules;
        this.tx = tx;
    }

    public BatchResult apply(List<PaymentEvent> batch) {
        return tx.execute(status -> {
            store.systemContext();
            int posted = 0, replayed = 0, rejected = 0, ignored = 0;
            for (PaymentEvent e : batch) {
                Optional<JournalEntry> entry = toEntry(e);
                if (entry.isEmpty()) {
                    ignored++;
                    continue;
                }
                JournalEntry je = entry.get();
                if (je.postingType() == PostingType.CAPTURE && store.merchantFrozen(e.merchantId())) {
                    // Business rejection, not a technical failure: payment-service compensates (ADR-0003).
                    events.rejected(e.merchantId(), "payment", e.paymentId(), je.postingType().code(), "merchant_frozen",
                            "Merchant ledger accounts are frozen");
                    rejected++;
                    continue;
                }
                Map<AccountType, UUID> accounts = store.accountsFor(e.merchantId(), e.currency());
                if (store.insert(je, accounts)) {
                    events.posted(je, accounts);
                    posted++;
                } else {
                    replayed++;
                }
            }
            if (replayed > 0) log.info("Skipped {} replayed posting(s)", replayed);
            return new BatchResult(posted, replayed, rejected, ignored);
        });
    }

    private Optional<JournalEntry> toEntry(PaymentEvent e) {
        return switch (e.kind()) {
            case CAPTURED -> Optional.of(rules.capture(e.merchantId(), e.paymentId(), e.amountMinor(), e.currency(), e.occurredAt()));
            case REFUNDED -> Optional.of(rules.refund(e.merchantId(), e.refundId(), e.amountMinor(), e.currency(), e.occurredAt()));
            // A reversal undoes the capture entry exactly; if the capture was never posted
            // (it was the rejected posting), there is nothing to undo.
            case REVERSED -> store.find(JournalEntry.idFor(e.paymentId(), PostingType.CAPTURE))
                    .map(capture -> rules.reversal(capture, e.occurredAt()));
        };
    }
}
