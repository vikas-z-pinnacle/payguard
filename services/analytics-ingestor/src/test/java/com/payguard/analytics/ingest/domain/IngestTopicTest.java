package com.payguard.analytics.ingest.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payguard.analytics.core.InvalidEventException;
import com.payguard.analytics.ingest.domain.IngestTopic.Row;
import com.payguard.events.common.FraudDecision;
import com.payguard.events.notifications.DeliveryOutcome;
import com.payguard.events.payments.PaymentDeclined;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.AnalyticsEvents.Pay;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IngestTopicTest {

    private static final UUID MERCHANT = UUID.fromString("0193a1b2-0000-7000-8000-0000000000aa");
    private static final Instant AT = Instant.parse("2026-03-10T10:15:30.123456Z");

    @Test
    void captureEventCarriesTheMovedAmountAndTruncatesToMillis() {
        Pay p = Pay.of(MERCHANT, 14_999, AT).withCountry("NG").withBrand("mastercard");
        List<Row> rows = IngestTopic.PAYMENTS.rows(AnalyticsEvents.captured(p));

        assertThat(rows).hasSize(1);
        Map<String, Object> r = rows.getFirst().values();
        assertThat(rows.getFirst().table()).isEqualTo("payment_events");
        assertThat(r).containsEntry("event_type", "PaymentCaptured")
                .containsEntry("merchant_id", MERCHANT.toString())
                .containsEntry("payment_id", p.payment().toString())
                .containsEntry("status", "CAPTURED")
                .containsEntry("event_amount_minor", 14_999L)
                .containsEntry("amount_captured_minor", 14_999L)
                .containsEntry("ip_country", "NG")
                .containsEntry("card_brand", "mastercard")
                .containsEntry("occurred_at", "2026-03-10 10:15:30.123")
                .containsEntry("decline_source", "");
        assertThat(r).doesNotContainKey("ingested_at"); // server default
    }

    @Test
    void fraudDeclineKeepsSourceCodeAndReasons() {
        Map<String, Object> r = IngestTopic.PAYMENTS.rows(AnalyticsEvents.declinedByFraud(Pay.of(MERCHANT, 900_000, AT).withScore(93)))
                .getFirst().values();
        assertThat(r).containsEntry("decline_source", "FRAUD").containsEntry("decline_code", "fraud_declined")
                .containsEntry("fraud_decision", "DECLINE").containsEntry("fraud_score", 93)
                .containsEntry("fraud_reasons", List.of("velocity_cards_per_ip_10m"))
                .containsEntry("event_amount_minor", 0L);
    }

    @Test
    void fraudDecisionRowUsesReasonCodes() {
        Row row = IngestTopic.FRAUD.rows(AnalyticsEvents.fraudDecision(Pay.of(MERCHANT, 5_000, AT).withScore(71), FraudDecision.REVIEW,
                List.of("high_amount_new_card", "ip_country_mismatch"))).getFirst();
        assertThat(row.table()).isEqualTo("fraud_decisions");
        assertThat(row.values()).containsEntry("decision", "REVIEW").containsEntry("score", 71)
                .containsEntry("reasons", List.of("high_amount_new_card", "ip_country_mismatch"))
                .containsEntry("decided_at", "2026-03-10 10:15:30.123");
    }

    @Test
    void journalEntryBecomesOneRowPerLineAttributedToTheEntryMerchant() {
        List<Row> rows = IngestTopic.LEDGER.rows(AnalyticsEvents.captureEntry(Pay.of(MERCHANT, 10_000, AT), 200));
        assertThat(rows).hasSize(3).allSatisfy(r -> assertThat(r.values()).containsEntry("merchant_id", MERCHANT.toString()));
        assertThat(rows).extracting(r -> r.values().get("line_no")).containsExactly(1, 2, 3);
        assertThat(rows).extracting(r -> r.values().get("account_type"))
                .containsExactly("platform_acquirer_receivable", "merchant_pending", "platform_fees_revenue");
        assertThat(rows.get(2).values()).containsEntry("direction", "CREDIT").containsEntry("amount_minor", 200L);
    }

    @Test
    void webhookTimeoutHasNoHttpStatus() {
        Map<String, Object> r = IngestTopic.WEBHOOKS.rows(AnalyticsEvents.webhookAttempt(MERCHANT, AT, null, DeliveryOutcome.FAILED_RETRYING))
                .getFirst().values();
        assertThat(r).containsEntry("http_status", 0).containsEntry("error_code", "timeout").containsEntry("outcome", "FAILED_RETRYING");
    }

    @Test
    void outOfRangeScoreIsInvalidAndUnrelatedRecordsAreIgnored() {
        PaymentDeclined bad = AnalyticsEvents.declinedByFraud(Pay.of(MERCHANT, 1, AT));
        bad.getPayment().getFraud().setScore(140);
        assertThatThrownBy(() -> IngestTopic.PAYMENTS.rows(bad)).isInstanceOf(InvalidEventException.class).hasMessageContaining("140");

        // A fraud decision on the payments topic is not a payment event: no rows, not an error.
        assertThat(IngestTopic.PAYMENTS.rows(AnalyticsEvents.fraudDecision(Pay.of(MERCHANT, 1, AT), FraudDecision.APPROVE, List.of())))
                .isEmpty();
    }
}
