package com.payguard.analytics.ingest.domain;

import static com.payguard.analytics.core.AvroFields.has;
import static com.payguard.analytics.core.AvroFields.instant;
import static com.payguard.analytics.core.AvroFields.longValue;
import static com.payguard.analytics.core.AvroFields.record;
import static com.payguard.analytics.core.AvroFields.string;
import static com.payguard.analytics.core.AvroFields.uuid;

import com.payguard.analytics.core.FraudDecisionView;
import com.payguard.analytics.core.InvalidEventException;
import com.payguard.analytics.core.PaymentEventView;
import com.payguard.analytics.core.Topics;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;

/**
 * Which ClickHouse table each topic feeds, and how an event becomes rows. Column names match
 * analytics/clickhouse/migrations/V002__fact_tables.sql; columns with defaults (ingested_at) are
 * left out. Records on a topic that aren't relevant (other event types) produce no rows.
 */
public enum IngestTopic {

    PAYMENTS(Topics.PAYMENT_EVENTS, "payment_events") {
        @Override
        public List<Row> rows(GenericRecord event) {
            return PaymentEventView.from(event).map(v -> List.of(paymentRow(v))).orElse(List.of());
        }
    },
    FRAUD(Topics.FRAUD_DECISIONS, "fraud_decisions") {
        @Override
        public List<Row> rows(GenericRecord event) {
            return FraudDecisionView.from(event).map(v -> List.of(fraudRow(v))).orElse(List.of());
        }
    },
    LEDGER(Topics.LEDGER_POSTINGS, "ledger_lines") {
        @Override
        public List<Row> rows(GenericRecord event) {
            return "JournalEntryPosted".equals(event.getSchema().getName()) ? ledgerRows(event) : List.of();
        }
    },
    WEBHOOKS(Topics.WEBHOOK_DELIVERIES, "webhook_deliveries") {
        @Override
        public List<Row> rows(GenericRecord event) {
            return "WebhookDeliveryAttempted".equals(event.getSchema().getName()) ? List.of(webhookRow(event)) : List.of();
        }
    };

    /** One row for one table; {@code eventTime} feeds the freshness metric. */
    public record Row(String table, Map<String, Object> values, Instant eventTime) {}

    private static final DateTimeFormatter DATETIME64 = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private final String topic;
    private final String table;

    IngestTopic(String topic, String table) {
        this.topic = topic;
        this.table = table;
    }

    public String topic() {
        return topic;
    }

    public String table() {
        return table;
    }

    /**
     * @throws InvalidEventException when the event is relevant but malformed (goes to the DLT)
     */
    public abstract List<Row> rows(GenericRecord event);

    public static IngestTopic of(String topic) {
        return Arrays.stream(values()).filter(t -> t.topic.equals(topic)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Not an ingested topic: " + topic));
    }

    /** DateTime64(3) text in UTC, accepted by JSONEachRow. */
    public static String time(Instant instant) {
        return DATETIME64.format(instant);
    }

    private static Row paymentRow(PaymentEventView v) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("event_id", v.eventId().toString());
        r.put("event_type", v.eventType());
        r.put("occurred_at", time(v.occurredAt()));
        r.put("merchant_id", v.merchantId().toString());
        r.put("payment_id", v.paymentId().toString());
        r.put("aggregate_version", uint32(v.aggregateVersion(), "aggregate_version"));
        r.put("status", v.status());
        r.put("capture_method", v.captureMethod());
        r.put("currency", v.currency());
        r.put("amount_minor", v.amountMinor());
        r.put("amount_captured_minor", v.amountCapturedMinor());
        r.put("amount_refunded_minor", v.amountRefundedMinor());
        r.put("event_amount_minor", v.eventAmountMinor());
        r.put("card_brand", v.cardBrand());
        r.put("card_country", v.cardCountry());
        r.put("card_funding", v.cardFunding());
        r.put("card_bin", v.cardBin());
        r.put("card_fingerprint", v.cardFingerprint());
        r.put("customer_email_hash", v.customerEmailHash());
        r.put("ip_country", v.ipCountry());
        r.put("device_type", v.deviceType());
        r.put("billing_country", v.billingCountry());
        r.put("fraud_decision", v.fraudDecision());
        r.put("fraud_score", v.fraudScore());
        r.put("fraud_reasons", v.fraudReasons());
        r.put("fraud_degraded", v.fraudDegraded());
        r.put("fraud_unscored", v.fraudUnscored());
        r.put("decline_source", v.declineSource());
        r.put("decline_code", v.declineCode());
        r.put("created_at", time(v.createdAt()));
        return new Row("payment_events", r, v.occurredAt());
    }

    private static Row fraudRow(FraudDecisionView v) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("decided_at", time(v.decidedAt()));
        r.put("merchant_id", v.merchantId().toString());
        r.put("payment_id", v.paymentId().toString());
        r.put("event_id", v.eventId().toString());
        r.put("decision", v.decision());
        r.put("score", v.score());
        r.put("reasons", v.reasons());
        r.put("degraded", v.degraded());
        r.put("model_version", v.modelVersion());
        r.put("latency_micros", Math.min(Math.max(v.latencyMicros(), 0L), 0xFFFF_FFFFL));
        r.put("amount_minor", v.amountMinor());
        r.put("currency", v.currency());
        r.put("card_fingerprint", v.cardFingerprint());
        return new Row("fraud_decisions", r, v.decidedAt());
    }

    private static List<Row> ledgerRows(GenericRecord event) {
        GenericRecord envelope = record(event, "envelope");
        UUID merchant = uuid(envelope, "merchant_id");
        Instant postedAt = instant(event, "posted_at");
        Object lines = event.get("lines");
        if (!(lines instanceof Collection<?> items) || items.isEmpty()) throw new InvalidEventException("Journal entry without lines");
        List<Row> rows = new ArrayList<>(items.size());
        int lineNo = 0;
        for (Object item : items) {
            if (!(item instanceof GenericRecord line)) throw new InvalidEventException("Journal line is not a record");
            GenericRecord amount = record(line, "amount");
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("posted_at", time(postedAt));
            // Attributed to the entry's merchant, so platform-account lines (fees) chart per merchant.
            r.put("merchant_id", merchant.toString());
            r.put("entry_id", uuid(event, "entry_id").toString());
            r.put("line_no", ++lineNo);
            r.put("source_type", string(event, "source_type"));
            r.put("source_id", uuid(event, "source_id").toString());
            r.put("posting_type", string(event, "posting_type"));
            r.put("account_type", string(line, "account_type"));
            r.put("direction", string(line, "direction"));
            r.put("amount_minor", longValue(amount, "amount_minor"));
            r.put("currency", string(amount, "currency"));
            rows.add(new Row("ledger_lines", r, postedAt));
        }
        return rows;
    }

    private static Row webhookRow(GenericRecord event) {
        GenericRecord envelope = record(event, "envelope");
        Instant attemptedAt = instant(event, "attempted_at");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("attempted_at", time(attemptedAt));
        r.put("merchant_id", uuid(envelope, "merchant_id").toString());
        r.put("delivery_id", uuid(event, "delivery_id").toString());
        r.put("event_id", uuid(event, "event_id").toString());
        r.put("endpoint_id", uuid(event, "endpoint_id").toString());
        r.put("event_type", string(event, "event_type"));
        r.put("attempt", Math.min(Math.max(longValue(event, "attempt"), 0L), 65_535L));
        r.put("outcome", string(event, "outcome"));
        r.put("http_status", has(event, "http_status") && event.get("http_status") instanceof Number n ? n.intValue() : 0);
        r.put("latency_ms", Math.max(longValue(event, "latency_ms"), 0L));
        r.put("error_code", string(event, "error_code"));
        return new Row("webhook_deliveries", r, attemptedAt);
    }

    private static long uint32(long value, String field) {
        if (value < 0 || value > 0xFFFF_FFFFL) throw new InvalidEventException(field + " out of UInt32 range: " + value);
        return value;
    }
}
