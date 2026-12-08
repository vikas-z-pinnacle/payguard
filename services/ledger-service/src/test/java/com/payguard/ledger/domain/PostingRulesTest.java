package com.payguard.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payguard.common.db.UuidV7;
import com.payguard.ledger.domain.Ledger.AccountType;
import com.payguard.ledger.domain.Ledger.Direction;
import com.payguard.ledger.domain.Ledger.JournalEntry;
import com.payguard.ledger.domain.Ledger.Line;
import com.payguard.ledger.domain.Ledger.PostingType;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PostingRulesTest {

    private final PostingRules rules = new PostingRules(PostingRules.FeePolicy.basisPoints(200));
    private final UUID merchant = UUID.randomUUID();
    private final UUID payment = UuidV7.generate(Clock.systemUTC());
    private final Instant now = Instant.now();

    private static long net(JournalEntry e, AccountType type) {
        return e.lines().stream().filter(l -> l.account() == type)
                .mapToLong(l -> l.direction() == type.normalSide ? l.amountMinor() : -l.amountMinor()).sum();
    }

    @Test
    void captureSplitsAmountBetweenMerchantAndFee() {
        JournalEntry e = rules.capture(merchant, payment, 10_000, "INR", now);
        assertThat(net(e, AccountType.PLATFORM_ACQUIRER_RECEIVABLE)).isEqualTo(10_000);
        assertThat(net(e, AccountType.MERCHANT_PENDING)).isEqualTo(9_800);
        assertThat(net(e, AccountType.PLATFORM_FEES_REVENUE)).isEqualTo(200);
        assertThat(e.id()).isEqualTo(UuidV7.derived(payment, "capture"));
    }

    @Test
    void feeRoundsHalfUpAndTinyAmountsHaveNoFeeLine() {
        assertThat(net(rules.capture(merchant, payment, 125, "INR", now), AccountType.PLATFORM_FEES_REVENUE)).isEqualTo(3); // 2.5 -> 3
        JournalEntry tiny = rules.capture(merchant, payment, 24, "INR", now);                                                  // 0.48 -> 0
        assertThat(tiny.lines()).hasSize(2);
        assertThat(net(tiny, AccountType.MERCHANT_PENDING)).isEqualTo(24);
    }

    @Test
    void reversalUndoesTheCaptureExactly() {
        JournalEntry capture = rules.capture(merchant, payment, 10_000, "INR", now);
        JournalEntry reversal = rules.reversal(capture, now);
        for (AccountType t : AccountType.values()) {
            assertThat(net(capture, t) + net(reversal, t)).as(t.name()).isZero();
        }
        assertThat(reversal.postingType()).isEqualTo(PostingType.REVERSAL);
        assertThat(reversal.id()).isNotEqualTo(capture.id());
    }

    @Test
    void everyRuleProducesABalancedEntry() {
        UUID payout = UuidV7.generate(Clock.systemUTC());
        List<JournalEntry> all = List.of(
                rules.capture(merchant, payment, 4_999, "INR", now),
                rules.refund(merchant, UuidV7.generate(Clock.systemUTC()), 1_000, "INR", now),
                rules.settlement(merchant, UuidV7.generate(Clock.systemUTC()), 4_899, "INR", now),
                rules.payoutReserve(merchant, payout, 3_000, "INR", now),
                rules.payoutRelease(merchant, payout, 3_000, "INR", now),
                rules.payoutSettle(merchant, payout, 3_000, "INR", now));
        all.forEach(e -> assertThat(e.lines().stream()
                .mapToLong(l -> l.direction() == Direction.DEBIT ? l.amountMinor() : -l.amountMinor()).sum()).isZero());
    }

    @Test
    void entryInvariantsRejectBadEntries() {
        Line debit = new Line(AccountType.PLATFORM_ACQUIRER_RECEIVABLE, null, "INR", Direction.DEBIT, 100);
        Line credit = new Line(AccountType.MERCHANT_PENDING, merchant, "INR", Direction.CREDIT, 99);
        assertThatThrownBy(() -> JournalEntry.of(merchant, "payment", payment, PostingType.CAPTURE, now, List.of(debit, credit)))
                .hasMessageContaining("not balanced");
        assertThatThrownBy(() -> JournalEntry.of(merchant, "payment", payment, PostingType.CAPTURE, now, List.of(debit)))
                .hasMessageContaining("at least two");
        assertThatThrownBy(() -> new Line(AccountType.MERCHANT_PENDING, null, "INR", Direction.CREDIT, 1))
                .hasMessageContaining("Platform accounts");
        Line rightAmount = new Line(AccountType.MERCHANT_PENDING, merchant, "INR", Direction.CREDIT, 100);
        assertThatThrownBy(() -> new JournalEntry(UUID.randomUUID(), merchant, "payment", payment, PostingType.CAPTURE, now,
                List.of(debit, rightAmount))).hasMessageContaining("derived");
    }
}
