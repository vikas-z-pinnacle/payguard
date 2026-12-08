package com.payguard.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.events.common.Money;
import com.payguard.events.common.PayoutStatus;
import com.payguard.events.payments.PayoutDetails;
import com.payguard.events.payments.PayoutRequested;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.AnalyticsEvents.Pay;
import com.payguard.test.OpenApiContract;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NotificationDomainTest {

    private static final String PUBLIC = "public/payguard-v1.yaml";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void retriesBackOffWithJitterAndStopAfter72Hours() {
        Instant created = Instant.parse("2026-12-05T10:00:00Z");
        Instant next = DeliveryRules.nextAttempt(1, created, created).orElseThrow();
        assertThat(Duration.between(created, next)).isBetween(Duration.ofSeconds(54), Duration.ofSeconds(66)); // 1 min ±10%
        assertThat(Duration.between(created, DeliveryRules.nextAttempt(4, created, created).orElseThrow()))
                .isBetween(Duration.ofMinutes(108), Duration.ofMinutes(132));                               // 2 h ±10%
        // After ~2.5 days the next 24 h step would pass the 72 h horizon: exhausted.
        assertThat(DeliveryRules.nextAttempt(9, created, created.plus(Duration.ofHours(60)))).isEmpty();
    }

    @Test
    void circuitOpensAfterFiveConsecutiveFailuresAndIsCapped() {
        assertThat(DeliveryRules.circuitOpenFor(4)).isEmpty();
        assertThat(DeliveryRules.circuitOpenFor(5)).contains(Duration.ofMinutes(1));
        assertThat(DeliveryRules.circuitOpenFor(7)).contains(Duration.ofMinutes(4));
        assertThat(DeliveryRules.circuitOpenFor(50)).contains(Duration.ofHours(1));
    }

    @Test
    void signatureIsWhatMerchantsVerifyAndCarriesBothSecretsDuringRotation() throws Exception {
        byte[] body = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
        String header = DeliveryRules.signature(1_733_400_000L, body, List.of("whsec_new", "whsec_old"));

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_old".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expectedOld = HexFormat.of().formatHex(mac.doFinal("1733400000.{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8)));
        assertThat(header).startsWith("t=1733400000,v1=").endsWith(",v1=" + expectedOld);
        assertThat(header.split(",v1=")).hasSize(3);
    }

    @ParameterizedTest
    @CsvSource({
            "10.1.2.3,false", "172.16.0.1,false", "192.168.1.1,false", "127.0.0.1,false", "169.254.169.254,false",
            "100.64.0.1,false", "0.0.0.0,false", "::1,false", "fd00::1,false", "fe80::1,false", "::ffff:10.0.0.1,false",
            "8.8.8.8,true", "1.1.1.1,true", "2606:4700:4700::1111,true", "::ffff:8.8.8.8,true"})
    void onlyPublicAddressesMayBeContacted(String ip, boolean allowed) throws Exception {
        assertThat(EgressPolicy.isPublic(InetAddress.getByName(ip))).isEqualTo(allowed);
    }

    @Test
    void capturedPaymentRendersAsThePublicEventContract() throws Exception {
        Pay p = Pay.of(UUID.randomUUID(), 14_999, Instant.parse("2026-12-05T10:00:00Z"));
        var w = WebhookEvents.render(AnalyticsEvents.captured(p), true).orElseThrow();
        var node = json.valueToTree(w.body());
        OpenApiContract.assertMatches(PUBLIC, "Event", node);
        OpenApiContract.assertMatches(PUBLIC, "Payment", node.at("/data/object"));
        assertThat(node.get("type").asText()).isEqualTo("payment.captured");
        assertThat(node.get("id").asText()).isEqualTo("evt_" + w.eventId().toString().replace("-", ""));
        assertThat(node.at("/data/object/captured_at").asText()).isEqualTo("2026-12-05T10:00:00Z");
    }

    @Test
    void refundsAndPayoutsRenderTheirOwnObjects() {
        Pay p = Pay.of(UUID.randomUUID(), 10_000, Instant.now());
        var refund = json.valueToTree(WebhookEvents.render(AnalyticsEvents.refunded(p, 2_500), false).orElseThrow().body());
        OpenApiContract.assertMatches(PUBLIC, "Refund", refund.at("/data/object"));
        assertThat(refund.get("livemode").asBoolean()).isFalse();

        PayoutRequested payout = PayoutRequested.newBuilder()
                .setEnvelope(AnalyticsEvents.authorized(p).getEnvelope())
                .setPayout(PayoutDetails.newBuilder().setPayoutId(UUID.randomUUID()).setStatus(PayoutStatus.PENDING)
                        .setAmount(new Money(5_000L, "INR")).setBankAccountId(UUID.randomUUID()).setBankAccountLast4("9012")
                        .setCreatedAt(Instant.now()).build())
                .build();
        var rendered = WebhookEvents.render(payout, true).orElseThrow();
        assertThat(rendered.type()).isEqualTo("payout.pending");
        OpenApiContract.assertMatches(PUBLIC, "Payout", json.valueToTree(rendered.body()).at("/data/object"));
        assertThat(WebhookEvents.render("not an event", true)).isEmpty();
        assertThat(WebhookEvents.subscribed(List.of("*"), "payout.paid")).isTrue();
        assertThat(WebhookEvents.subscribed(List.of("payment.captured"), "payout.paid")).isFalse();
    }
}
