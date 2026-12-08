package com.payguard.analytics.core;

import static com.payguard.analytics.core.AvroFields.bool;
import static com.payguard.analytics.core.AvroFields.has;
import static com.payguard.analytics.core.AvroFields.instant;
import static com.payguard.analytics.core.AvroFields.longValue;
import static com.payguard.analytics.core.AvroFields.record;
import static com.payguard.analytics.core.AvroFields.string;
import static com.payguard.analytics.core.AvroFields.strings;
import static com.payguard.analytics.core.AvroFields.uuid;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;

/** A FraudDecisionMade event, flattened (ClickHouse {@code fraud_decisions}; live fraud alerts). */
public record FraudDecisionView(
        UUID eventId, Instant decidedAt, UUID merchantId, UUID paymentId, String decision, int score,
        List<String> reasons, boolean degraded, String modelVersion, long latencyMicros,
        long amountMinor, String currency, String cardFingerprint) {

    /** Score from which an approval is still shown as an alert (default review score 60 minus 10). */
    public static final int ALERT_SCORE = 50;

    public boolean isAlert() {
        return !"APPROVE".equals(decision) || score >= ALERT_SCORE;
    }

    public static Optional<FraudDecisionView> from(GenericRecord event) {
        if (!"FraudDecisionMade".equals(event.getSchema().getName()) || !has(event, "envelope")) return Optional.empty();
        GenericRecord envelope = record(event, "envelope");
        GenericRecord amount = record(event, "amount");
        int score = (int) longValue(event, "score");
        if (score < 0 || score > 100) throw new InvalidEventException("Fraud score out of range: " + score);
        return Optional.of(new FraudDecisionView(
                uuid(envelope, "event_id"), instant(envelope, "occurred_at"), uuid(envelope, "merchant_id"),
                uuid(event, "payment_id"), string(event, "decision"), score, List.copyOf(strings(event, "reasons", "code")),
                bool(event, "degraded"), string(event, "model_version"), longValue(event, "latency_micros"),
                longValue(amount, "amount_minor"), string(amount, "currency"), string(event, "card_fingerprint")));
    }
}
