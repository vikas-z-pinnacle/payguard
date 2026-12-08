package com.payguard.ledger.domain;

import com.payguard.common.db.UuidV7;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Core ledger types. Invariants are enforced here AND by the database (deferred trigger, ADR-0010). */
public final class Ledger {

    private Ledger() {}

    public enum Direction {
        DEBIT('D'), CREDIT('C');

        public final char code;

        Direction(char code) { this.code = code; }

        public Direction opposite() { return this == DEBIT ? CREDIT : DEBIT; }
    }

    /** Account types and their normal side (the side that increases the balance). */
    public enum AccountType {
        MERCHANT_PENDING(Direction.CREDIT, false),
        MERCHANT_AVAILABLE(Direction.CREDIT, false),
        MERCHANT_RESERVED(Direction.CREDIT, false),
        MERCHANT_REFUNDS_PAYABLE(Direction.CREDIT, false),
        PLATFORM_ACQUIRER_RECEIVABLE(Direction.DEBIT, true),
        PLATFORM_FEES_REVENUE(Direction.CREDIT, true),
        PLATFORM_PAYOUTS_IN_TRANSIT(Direction.CREDIT, true);

        public final Direction normalSide;
        public final boolean platform;

        AccountType(Direction normalSide, boolean platform) {
            this.normalSide = normalSide;
            this.platform = platform;
        }

        public String code() { return name().toLowerCase(); }
    }

    public enum PostingType {
        CAPTURE, REFUND, REVERSAL, PAYOUT_RESERVE, PAYOUT_RELEASE, PAYOUT_SETTLE, SETTLEMENT;

        public String code() { return name().toLowerCase(); }
    }

    /** One debit or credit. {@code merchantId} is the account owner, null for platform accounts. */
    public record Line(AccountType account, UUID merchantId, String currency, Direction direction, long amountMinor) {
        public Line {
            if (amountMinor <= 0) throw new IllegalArgumentException("Line amounts must be positive");
            if (account.platform != (merchantId == null)) throw new IllegalArgumentException("Platform accounts have no merchant");
        }

        public Line reversed() {
            return new Line(account, merchantId, currency, direction.opposite(), amountMinor);
        }
    }

    /**
     * A balanced journal entry. Its id is derived from (source_id, posting_type), so the same
     * business fact always produces the same id and a replay is rejected by the primary key.
     */
    public record JournalEntry(UUID id, UUID merchantId, String sourceType, UUID sourceId, PostingType postingType,
            Instant occurredAt, List<Line> lines) {

        public JournalEntry {
            lines = List.copyOf(lines);
            if (lines.size() < 2) throw new IllegalArgumentException("An entry needs at least two lines");
            Map<String, Long> net = new HashMap<>();
            for (Line l : lines) {
                net.merge(l.currency(), l.direction() == Direction.DEBIT ? l.amountMinor() : -l.amountMinor(), Long::sum);
            }
            if (net.values().stream().anyMatch(v -> v != 0)) {
                throw new IllegalArgumentException("Entry is not balanced: " + net);
            }
            if (!id.equals(idFor(sourceId, postingType))) throw new IllegalArgumentException("Entry id must be derived from its source");
        }

        public static UUID idFor(UUID sourceId, PostingType postingType) {
            return UuidV7.derived(sourceId, postingType.code());
        }

        public static JournalEntry of(UUID merchantId, String sourceType, UUID sourceId, PostingType type, Instant occurredAt,
                List<Line> lines) {
            return new JournalEntry(idFor(sourceId, type), merchantId, sourceType, sourceId, type, occurredAt, lines);
        }
    }
}
