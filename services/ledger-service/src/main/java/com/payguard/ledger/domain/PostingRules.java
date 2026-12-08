package com.payguard.ledger.domain;

import static com.payguard.ledger.domain.Ledger.AccountType.MERCHANT_AVAILABLE;
import static com.payguard.ledger.domain.Ledger.AccountType.MERCHANT_PENDING;
import static com.payguard.ledger.domain.Ledger.AccountType.MERCHANT_RESERVED;
import static com.payguard.ledger.domain.Ledger.AccountType.PLATFORM_ACQUIRER_RECEIVABLE;
import static com.payguard.ledger.domain.Ledger.AccountType.PLATFORM_FEES_REVENUE;
import static com.payguard.ledger.domain.Ledger.AccountType.PLATFORM_PAYOUTS_IN_TRANSIT;
import static com.payguard.ledger.domain.Ledger.Direction.CREDIT;
import static com.payguard.ledger.domain.Ledger.Direction.DEBIT;

import com.payguard.ledger.domain.Ledger.JournalEntry;
import com.payguard.ledger.domain.Ledger.Line;
import com.payguard.ledger.domain.Ledger.PostingType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Which accounts move for each business event. Every method returns a balanced entry. */
public final class PostingRules {

    /** Processing fee in basis points of the captured amount, rounded half up. */
    public interface FeePolicy {
        long feeFor(UUID merchantId, long amountMinor, String currency);

        static FeePolicy basisPoints(long bps) {
            return (merchant, amount, currency) -> (amount * bps + 5_000) / 10_000;
        }
    }

    private final FeePolicy fees;

    public PostingRules(FeePolicy fees) {
        this.fees = fees;
    }

    /** Captured funds: owed by the acquirer, owed to the merchant (pending) minus our fee. */
    public JournalEntry capture(UUID merchantId, UUID paymentId, long amount, String currency, Instant at) {
        long fee = fees.feeFor(merchantId, amount, currency);
        List<Line> lines = new ArrayList<>();
        lines.add(new Line(PLATFORM_ACQUIRER_RECEIVABLE, null, currency, DEBIT, amount));
        lines.add(new Line(MERCHANT_PENDING, merchantId, currency, CREDIT, amount - fee));
        if (fee > 0) lines.add(new Line(PLATFORM_FEES_REVENUE, null, currency, CREDIT, fee));
        return JournalEntry.of(merchantId, "payment", paymentId, PostingType.CAPTURE, at, lines);
    }

    /** Refund: the merchant's pending balance pays it back to the acquirer. The fee is not returned. */
    public JournalEntry refund(UUID merchantId, UUID refundId, long amount, String currency, Instant at) {
        return JournalEntry.of(merchantId, "refund", refundId, PostingType.REFUND, at, List.of(
                new Line(MERCHANT_PENDING, merchantId, currency, DEBIT, amount),
                new Line(PLATFORM_ACQUIRER_RECEIVABLE, null, currency, CREDIT, amount)));
    }

    /** Compensation: exactly undo the capture entry (every line flipped). */
    public JournalEntry reversal(JournalEntry capture, Instant at) {
        return JournalEntry.of(capture.merchantId(), "payment", capture.sourceId(), PostingType.REVERSAL, at,
                capture.lines().stream().map(Line::reversed).toList());
    }

    /** Pending funds become available to pay out (daily settlement). */
    public JournalEntry settlement(UUID merchantId, UUID settlementId, long amount, String currency, Instant at) {
        return JournalEntry.of(merchantId, "settlement", settlementId, PostingType.SETTLEMENT, at, List.of(
                new Line(MERCHANT_PENDING, merchantId, currency, DEBIT, amount),
                new Line(MERCHANT_AVAILABLE, merchantId, currency, CREDIT, amount)));
    }

    public JournalEntry payoutReserve(UUID merchantId, UUID payoutId, long amount, String currency, Instant at) {
        return JournalEntry.of(merchantId, "payout", payoutId, PostingType.PAYOUT_RESERVE, at, List.of(
                new Line(MERCHANT_AVAILABLE, merchantId, currency, DEBIT, amount),
                new Line(MERCHANT_RESERVED, merchantId, currency, CREDIT, amount)));
    }

    public JournalEntry payoutRelease(UUID merchantId, UUID payoutId, long amount, String currency, Instant at) {
        return JournalEntry.of(merchantId, "payout", payoutId, PostingType.PAYOUT_RELEASE, at, List.of(
                new Line(MERCHANT_RESERVED, merchantId, currency, DEBIT, amount),
                new Line(MERCHANT_AVAILABLE, merchantId, currency, CREDIT, amount)));
    }

    public JournalEntry payoutSettle(UUID merchantId, UUID payoutId, long amount, String currency, Instant at) {
        return JournalEntry.of(merchantId, "payout", payoutId, PostingType.PAYOUT_SETTLE, at, List.of(
                new Line(MERCHANT_RESERVED, merchantId, currency, DEBIT, amount),
                new Line(PLATFORM_PAYOUTS_IN_TRANSIT, null, currency, CREDIT, amount)));
    }
}
