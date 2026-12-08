package com.payguard.test;

import com.payguard.events.common.CaptureMethod;
import com.payguard.events.common.EventEnvelope;
import com.payguard.events.common.FraudDecision;
import com.payguard.events.common.Money;
import com.payguard.events.common.PaymentStatus;
import com.payguard.events.fraud.FraudDecisionMade;
import com.payguard.events.fraud.FraudReason;
import com.payguard.events.ledger.Direction;
import com.payguard.events.ledger.JournalEntryPosted;
import com.payguard.events.ledger.JournalLine;
import com.payguard.events.notifications.DeliveryOutcome;
import com.payguard.events.notifications.WebhookDeliveryAttempted;
import com.payguard.events.payments.CardDetails;
import com.payguard.events.payments.DeclineSource;
import com.payguard.events.payments.FraudSummary;
import com.payguard.events.payments.PaymentAuthorized;
import com.payguard.events.payments.PaymentCaptured;
import com.payguard.events.payments.PaymentDeclined;
import com.payguard.events.payments.PaymentDetails;
import com.payguard.events.payments.RefundSucceeded;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Realistic Avro events (the generated contract classes) for analytics tests, and a producer
 * that writes them the way the outbox/Debezium path does (Confluent wire format,
 * TopicRecordNameStrategy, logical types).
 */
public final class AnalyticsEvents {

    private static final AtomicLong VERSION = new AtomicLong();

    private AnalyticsEvents() {}

    /** A payment's attributes; {@code with*} copies change one field. */
    public record Pay(UUID merchant, UUID payment, long amount, String currency, Instant at, String ipCountry, String cardBrand,
                      String deviceType, int score) {
        public static Pay of(UUID merchant, long amount, Instant at) {
            return new Pay(merchant, UUID.randomUUID(), amount, "INR", at, "IN", "visa", "mobile", 12);
        }

        public Pay withCountry(String c) { return new Pay(merchant, payment, amount, currency, at, c, cardBrand, deviceType, score); }
        public Pay withBrand(String b) { return new Pay(merchant, payment, amount, currency, at, ipCountry, b, deviceType, score); }
        public Pay withScore(int s) { return new Pay(merchant, payment, amount, currency, at, ipCountry, cardBrand, deviceType, s); }
        public Pay withCurrency(String c) { return new Pay(merchant, payment, amount, c, at, ipCountry, cardBrand, deviceType, score); }
        public Pay at(Instant t) { return new Pay(merchant, payment, amount, currency, t, ipCountry, cardBrand, deviceType, score); }
    }

    public static PaymentAuthorized authorized(Pay p) {
        return PaymentAuthorized.newBuilder().setEnvelope(envelope("PaymentAuthorized", p.merchant(), p.payment(), p.at()))
                .setPayment(details(p, PaymentStatus.AUTHORIZED, 0, FraudDecision.APPROVE, null))
                .setAcquirerReference("acq_" + p.payment()).setAuthorizedAt(p.at()).build();
    }

    public static PaymentCaptured captured(Pay p) {
        return PaymentCaptured.newBuilder().setEnvelope(envelope("PaymentCaptured", p.merchant(), p.payment(), p.at()))
                .setPayment(details(p, PaymentStatus.CAPTURED, p.amount(), FraudDecision.APPROVE, null))
                .setCapturedAmountMinor(p.amount()).setCapturedAt(p.at()).build();
    }

    public static PaymentDeclined declinedByFraud(Pay p) {
        return PaymentDeclined.newBuilder().setEnvelope(envelope("PaymentDeclined", p.merchant(), p.payment(), p.at()))
                .setPayment(details(p, PaymentStatus.DECLINED, 0, FraudDecision.DECLINE, "fraud_declined"))
                .setDeclineSource(DeclineSource.FRAUD).setDeclineCode("fraud_declined").build();
    }

    public static PaymentDeclined declinedByAcquirer(Pay p, String code) {
        return PaymentDeclined.newBuilder().setEnvelope(envelope("PaymentDeclined", p.merchant(), p.payment(), p.at()))
                .setPayment(details(p, PaymentStatus.DECLINED, 0, FraudDecision.APPROVE, code))
                .setDeclineSource(DeclineSource.ACQUIRER).setDeclineCode(code).build();
    }

    public static RefundSucceeded refunded(Pay p, long refundAmount) {
        PaymentDetails d = details(p, refundAmount < p.amount() ? PaymentStatus.PARTIALLY_REFUNDED : PaymentStatus.REFUNDED,
                p.amount(), FraudDecision.APPROVE, null);
        d.setAmountRefundedMinor(refundAmount);
        return RefundSucceeded.newBuilder().setEnvelope(envelope("RefundSucceeded", p.merchant(), p.payment(), p.at()))
                .setPayment(d).setRefundId(UUID.randomUUID()).setRefundAmountMinor(refundAmount).setReason(null).build();
    }

    public static FraudDecisionMade fraudDecision(Pay p, FraudDecision decision, List<String> reasonCodes) {
        return FraudDecisionMade.newBuilder().setEnvelope(envelope("FraudDecisionMade", p.merchant(), p.payment(), p.at()))
                .setPaymentId(p.payment()).setDecision(decision).setScore(p.score())
                .setReasons(reasonCodes.stream().map(c -> FraudReason.newBuilder().setCode(c).setPoints(20).setDetail(null).build()).toList())
                .setDegraded(false).setModelVersion("logistic-reference-1").setLatencyMicros(900)
                .setAmount(new Money(p.amount(), p.currency())).setCardFingerprint("fp_" + p.payment()).setFeatures(Map.of()).build();
    }

    /** Capture posting: debit acquirer receivable, credit merchant pending and fees revenue. */
    public static JournalEntryPosted captureEntry(Pay p, long fee) {
        UUID entry = UUID.randomUUID();
        return JournalEntryPosted.newBuilder().setEnvelope(envelope("JournalEntryPosted", p.merchant(), entry, p.at()))
                .setEntryId(entry).setSourceType("payment").setSourceId(p.payment()).setPostingType("capture")
                .setLines(List.of(
                        line("platform_acquirer_receivable", null, Direction.DEBIT, p.amount(), p.currency()),
                        line("merchant_pending", p.merchant(), Direction.CREDIT, p.amount() - fee, p.currency()),
                        line("platform_fees_revenue", null, Direction.CREDIT, fee, p.currency())))
                .setPostedAt(p.at()).build();
    }

    public static WebhookDeliveryAttempted webhookAttempt(UUID merchant, Instant at, Integer httpStatus, DeliveryOutcome outcome) {
        UUID delivery = UUID.randomUUID();
        return WebhookDeliveryAttempted.newBuilder().setEnvelope(envelope("WebhookDeliveryAttempted", merchant, delivery, at))
                .setDeliveryId(delivery).setEventId(UUID.randomUUID()).setEndpointId(UUID.randomUUID()).setEventType("payment.captured")
                .setAttempt(1).setOutcome(outcome).setHttpStatus(httpStatus).setLatencyMs(120)
                .setErrorCode(httpStatus == null ? "timeout" : null).setNextAttemptAt(null).setAttemptedAt(at).build();
    }

    /** Producer writing Confluent-framed Avro; key = aggregate id as on the real topics. */
    public static KafkaProducer<String, SpecificRecord> producer(String bootstrapServers, String schemaRegistryUrl) {
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put("schema.registry.url", schemaRegistryUrl);
        config.put("auto.register.schemas", true);
        config.put("value.subject.name.strategy", "io.confluent.kafka.serializers.subject.TopicRecordNameStrategy");
        config.put("avro.use.logical.type.converters", true);
        KafkaAvroSerializer serializer = new KafkaAvroSerializer();
        serializer.configure(config, false);
        @SuppressWarnings({"unchecked", "rawtypes"})
        org.apache.kafka.common.serialization.Serializer<SpecificRecord> values = (org.apache.kafka.common.serialization.Serializer) serializer;
        return new KafkaProducer<>(config, new StringSerializer(), values);
    }

    private static PaymentDetails details(Pay p, PaymentStatus status, long captured, FraudDecision decision, String declineCode) {
        return PaymentDetails.newBuilder()
                .setPaymentId(p.payment()).setStatus(status).setCaptureMethod(CaptureMethod.AUTOMATIC)
                .setAmountMinor(p.amount()).setAmountCapturedMinor(captured).setAmountRefundedMinor(0).setCurrency(p.currency())
                .setCard(CardDetails.newBuilder().setBrand(p.cardBrand()).setBin("424242").setLast4("4242").setCountry("IN")
                        .setFunding("credit").setFingerprint("fp_" + p.payment()).setExpMonth(12).setExpYear(2030).build())
                .setFraud(FraudSummary.newBuilder().setDecision(decision).setScore(p.score())
                        .setReasons(decision == FraudDecision.DECLINE ? List.of("velocity_cards_per_ip_10m") : List.of())
                        .setDegraded(false).setUnscored(false).setModelVersion("logistic-reference-1").build())
                .setCustomerEmailHash("eh_" + p.payment()).setIpCountry(p.ipCountry()).setDeviceType(p.deviceType())
                .setBillingCountry("IN").setDeclineCode(declineCode).setMetadata(Map.of()).setCreatedAt(p.at())
                .build();
    }

    private static EventEnvelope envelope(String type, UUID merchant, UUID aggregate, Instant at) {
        return EventEnvelope.newBuilder().setEventId(com.payguard.common.db.UuidV7.generate(java.time.Clock.systemUTC())).setEventType(type).setEventVersion(1).setOccurredAt(at)
                .setMerchantId(merchant).setAggregateId(aggregate).setAggregateVersion(VERSION.incrementAndGet())
                .setProducer("test").build();
    }

    private static JournalLine line(String accountType, UUID accountMerchant, Direction direction, long amount, String currency) {
        return JournalLine.newBuilder().setAccountId(UUID.randomUUID()).setAccountType(accountType).setAccountMerchantId(accountMerchant)
                .setDirection(direction).setAmount(new Money(amount, currency)).build();
    }
}
