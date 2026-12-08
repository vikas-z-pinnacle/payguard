package com.payguard.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.payguard.common.db.UuidV7;
import com.payguard.events.common.CaptureMethod;
import com.payguard.events.common.EventEnvelope;
import com.payguard.events.common.FraudDecision;
import com.payguard.events.common.PaymentStatus;
import com.payguard.events.payments.CardDetails;
import com.payguard.events.payments.FraudSummary;
import com.payguard.events.payments.PaymentAuthorized;
import com.payguard.events.payments.PaymentCaptured;
import com.payguard.events.payments.PaymentDetails;
import com.payguard.ledger.application.LedgerPorts.AccountBalance;
import com.payguard.ledger.application.SettlementService;
import com.payguard.ledger.domain.Ledger.AccountType;
import com.payguard.test.Containers;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Real Kafka: Avro payment events in, journal entries out. A duplicate delivery of the same
 * event (at-least-once) must not double-post; events the ledger doesn't post are skipped.
 */
@SpringBootTest(properties = {"payguard.ledger.settlement-cron=-", "logging.level.com.payguard.ledger=DEBUG"})
class LedgerKafkaIntegrationTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        LedgerTestSupport.database(r);
        r.add("spring.kafka.bootstrap-servers", () -> Containers.kafka().getBootstrapServers());
    }

    /**
     * Topics exist before services start (platform-provisioned in real environments). A consumer
     * subscribed to a missing topic only notices it at the next metadata refresh (5 min default).
     */
    @org.junit.jupiter.api.BeforeAll
    static void createTopics() throws Exception {
        try (var admin = org.apache.kafka.clients.admin.AdminClient.create(
                Map.of("bootstrap.servers", Containers.kafka().getBootstrapServers()))) {
            var existing = admin.listTopics().names().get();
            var wanted = List.of("payments.payment.events.v1", "merchants.merchant.state.v1", "ledger.posting.events.v1");
            var missing = wanted.stream().filter(t -> !existing.contains(t))
                    .map(t -> new org.apache.kafka.clients.admin.NewTopic(t, 3, (short) 1)).toList();
            if (!missing.isEmpty()) admin.createTopics(missing).all().get();
        }
    }

    @Autowired SettlementService balances;
    private final Clock clock = Clock.systemUTC();

    @Test
    void paymentEventsFromKafkaArePostedOnce() throws Exception {
        UUID merchant = UUID.randomUUID();
        UUID payment = UuidV7.generate(clock);
        PaymentDetails details = PaymentDetails.newBuilder()
                .setPaymentId(payment).setStatus(PaymentStatus.CAPTURED).setCaptureMethod(CaptureMethod.AUTOMATIC)
                .setAmountMinor(25_000).setAmountCapturedMinor(25_000).setCurrency("INR")
                .setCard(CardDetails.newBuilder().setBrand("visa").setBin("424242").setLast4("4242").setFingerprint("fp").build())
                .setFraud(FraudSummary.newBuilder().setDecision(FraudDecision.APPROVE).setScore(5).build())
                .setCreatedAt(Instant.now())
                .build();
        PaymentAuthorized authorized = PaymentAuthorized.newBuilder()
                .setEnvelope(envelope("PaymentAuthorized", merchant, payment, 1)).setPayment(details)
                .setAcquirerReference("acq_1").setAuthorizedAt(Instant.now()).build();
        PaymentCaptured captured = PaymentCaptured.newBuilder()
                .setEnvelope(envelope("PaymentCaptured", merchant, payment, 2)).setPayment(details)
                .setCapturedAmountMinor(25_000).setCapturedAt(Instant.now()).build();

        // Serializer instances passed to KafkaProducer are NOT configured by it: configure explicitly.
        KafkaAvroSerializer avro = new KafkaAvroSerializer();
        avro.configure(Map.of(
                "schema.registry.url", "mock://ledger-tests",
                "value.subject.name.strategy", "io.confluent.kafka.serializers.subject.TopicRecordNameStrategy",
                "avro.use.logical.type.converters", "true"), false);
        try (KafkaProducer<String, Object> producer = new KafkaProducer<>(
                Map.of("bootstrap.servers", Containers.kafka().getBootstrapServers()), new StringSerializer(), avro)) {
            String topic = "payments.payment.events.v1";
            producer.send(new ProducerRecord<>(topic, payment.toString(), authorized)).get();
            producer.send(new ProducerRecord<>(topic, payment.toString(), captured)).get();
            producer.send(new ProducerRecord<>(topic, payment.toString(), captured)).get();   // duplicate delivery
            producer.flush();
        }

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(pending(merchant)).isEqualTo(24_500));                          // 250.00 - 2% fee
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(pending(merchant)).as("duplicate not posted").isEqualTo(24_500));
    }

    private long pending(UUID merchant) {
        return balances.balances(merchant).stream().filter(b -> b.type() == AccountType.MERCHANT_PENDING)
                .mapToLong(AccountBalance::balanceMinor).sum();
    }

    private EventEnvelope envelope(String type, UUID merchant, UUID payment, long version) {
        return EventEnvelope.newBuilder().setEventId(UuidV7.generate(clock)).setEventType(type).setOccurredAt(Instant.now())
                .setMerchantId(merchant).setAggregateId(payment).setAggregateVersion(version).setProducer("test").build();
    }
}
