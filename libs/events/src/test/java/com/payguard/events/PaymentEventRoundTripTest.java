package com.payguard.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.payguard.events.common.CaptureMethod;
import com.payguard.events.common.EventEnvelope;
import com.payguard.events.common.FraudDecision;
import com.payguard.events.common.PaymentStatus;
import com.payguard.events.payments.CardDetails;
import com.payguard.events.payments.FraudSummary;
import com.payguard.events.payments.PaymentCaptured;
import com.payguard.events.payments.PaymentDetails;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.io.BinaryDecoder;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.apache.avro.specific.SpecificDatumWriter;
import org.junit.jupiter.api.Test;

/** Proves the generated classes serialise and deserialise, and shows how the payload size compares to the 1 KB planning figure. */
class PaymentEventRoundTripTest {

    @Test
    void paymentCapturedRoundTripsThroughAvroBinary() throws IOException {
        Instant now = Instant.parse("2026-12-05T10:15:30.123456Z");
        UUID paymentId = UUID.fromString("0193a1b2-0000-7000-8000-000000000001");
        UUID merchantId = UUID.fromString("0193a1b2-0000-7000-8000-0000000000aa");

        PaymentCaptured event = PaymentCaptured.newBuilder()
                .setEnvelope(EventEnvelope.newBuilder()
                        .setEventId(UUID.randomUUID())
                        .setEventType("PaymentCaptured")
                        .setOccurredAt(now)
                        .setMerchantId(merchantId)
                        .setAggregateId(paymentId)
                        .setAggregateVersion(3)
                        .setProducer("payment-service")
                        .build())
                .setPayment(PaymentDetails.newBuilder()
                        .setPaymentId(paymentId)
                        .setStatus(PaymentStatus.CAPTURED)
                        .setCaptureMethod(CaptureMethod.AUTOMATIC)
                        .setAmountMinor(4_999)
                        .setAmountCapturedMinor(4_999)
                        .setCurrency("INR")
                        .setCard(CardDetails.newBuilder()
                                .setBrand("visa").setBin("424242").setLast4("4242")
                                .setCountry("IN").setFunding("credit")
                                .setFingerprint("fp_9d0c7b5e2a1f")
                                .build())
                        .setFraud(FraudSummary.newBuilder()
                                .setDecision(FraudDecision.APPROVE).setScore(12)
                                .setReasons(List.of()).setModelVersion("gbm-2026-11")
                                .build())
                        .setIpCountry("IN").setDeviceType("mobile")
                        .setMetadata(Map.of("order_id", "ord_1001"))
                        .setCreatedAt(now)
                        .build())
                .setCapturedAmountMinor(4_999)
                .setCapturedAt(now)
                .build();

        byte[] bytes = serialise(event);
        PaymentCaptured decoded = deserialise(bytes);

        assertThat(decoded).isEqualTo(event);
        assertThat(decoded.getPayment().getFraud().getDecision()).isEqualTo(FraudDecision.APPROVE);
        assertThat(bytes.length).as("binary payload size in bytes").isLessThan(600);
    }

    private static byte[] serialise(PaymentCaptured event) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        new SpecificDatumWriter<>(PaymentCaptured.class).write(event, encoder);
        encoder.flush();
        return out.toByteArray();
    }

    private static PaymentCaptured deserialise(byte[] bytes) throws IOException {
        BinaryDecoder decoder = DecoderFactory.get().binaryDecoder(bytes, null);
        return new SpecificDatumReader<>(PaymentCaptured.class).read(null, decoder);
    }
}
