package com.payguard.analytics.core;

import static com.payguard.analytics.core.AvroFields.bool;
import static com.payguard.analytics.core.AvroFields.has;
import static com.payguard.analytics.core.AvroFields.instant;
import static com.payguard.analytics.core.AvroFields.longOrZero;
import static com.payguard.analytics.core.AvroFields.longValue;
import static com.payguard.analytics.core.AvroFields.record;
import static com.payguard.analytics.core.AvroFields.string;
import static com.payguard.analytics.core.AvroFields.strings;
import static com.payguard.analytics.core.AvroFields.uuid;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;

/**
 * One payment lifecycle event, flattened: the columns of ClickHouse {@code payment_events} and
 * the fields of the live feed. Empty string means "unknown" (matches the table design).
 */
public record PaymentEventView(
        UUID eventId, String eventType, Instant occurredAt, UUID merchantId, UUID paymentId, long aggregateVersion,
        String status, String captureMethod, String currency,
        long amountMinor, long amountCapturedMinor, long amountRefundedMinor, long eventAmountMinor,
        String cardBrand, String cardCountry, String cardFunding, String cardBin, String cardFingerprint,
        String customerEmailHash, String ipCountry, String deviceType, String billingCountry,
        String fraudDecision, int fraudScore, List<String> fraudReasons, boolean fraudDegraded, boolean fraudUnscored,
        String declineSource, String declineCode, Instant createdAt) {

    /** Every payment emits exactly one of these (docs/04-payment-state-machine.md). */
    public static final Set<String> OUTCOME_EVENTS = Set.of("PaymentAuthorized", "PaymentRequiresReview", "PaymentDeclined", "PaymentFailed");

    public boolean isOutcome() {
        return OUTCOME_EVENTS.contains(eventType);
    }

    /**
     * Empty for records on the topic that are not payment events (no {@code payment} field).
     *
     * @throws InvalidEventException when a payment event is malformed
     */
    public static Optional<PaymentEventView> from(GenericRecord event) {
        if (!has(event, "envelope") || !has(event, "payment")) return Optional.empty();
        GenericRecord envelope = record(event, "envelope");
        GenericRecord payment = record(event, "payment");
        GenericRecord card = record(payment, "card");
        GenericRecord fraud = record(payment, "fraud");
        String type = event.getSchema().getName();

        String declineCode = switch (type) {
            case "PaymentDeclined" -> string(event, "decline_code");
            case "PaymentFailed" -> string(event, "failure_code");
            default -> string(payment, "decline_code");
        };
        long eventAmount = switch (type) {
            case "PaymentCaptured" -> longValue(event, "captured_amount_minor");
            case "RefundSucceeded" -> longValue(event, "refund_amount_minor");
            case "PaymentReversed" -> longValue(event, "reversed_amount_minor");
            default -> 0L;
        };
        int score = (int) longValue(fraud, "score");
        if (score < 0 || score > 100) throw new InvalidEventException("Fraud score out of range: " + score);

        return Optional.of(new PaymentEventView(
                uuid(envelope, "event_id"), type, instant(envelope, "occurred_at"), uuid(envelope, "merchant_id"),
                uuid(payment, "payment_id"), longValue(envelope, "aggregate_version"),
                string(payment, "status"), string(payment, "capture_method"), string(payment, "currency"),
                longValue(payment, "amount_minor"), longOrZero(payment, "amount_captured_minor"),
                longOrZero(payment, "amount_refunded_minor"), eventAmount,
                string(card, "brand"), string(card, "country"), string(card, "funding"), string(card, "bin"),
                string(card, "fingerprint"),
                string(payment, "customer_email_hash"), string(payment, "ip_country"), string(payment, "device_type"),
                string(payment, "billing_country"),
                string(fraud, "decision"), score, List.copyOf(strings(fraud, "reasons", null)),
                bool(fraud, "degraded"), bool(fraud, "unscored"),
                type.equals("PaymentDeclined") ? string(event, "decline_source") : "",
                declineCode, instant(payment, "created_at")));
    }
}
