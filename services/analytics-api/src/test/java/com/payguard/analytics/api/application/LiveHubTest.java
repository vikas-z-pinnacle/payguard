package com.payguard.analytics.api.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.payguard.analytics.api.application.Views.FraudAlert;
import com.payguard.analytics.api.application.Views.LiveFrame;
import com.payguard.analytics.api.domain.Scope;
import com.payguard.analytics.core.FraudDecisionView;
import com.payguard.analytics.core.PaymentEventView;
import com.payguard.events.common.FraudDecision;
import com.payguard.test.AnalyticsEvents;
import com.payguard.test.AnalyticsEvents.Pay;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LiveHubTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final UUID A = UUID.randomUUID();
    private static final UUID B = UUID.randomUUID();

    private final LiveHub hub = new LiveHub(Clock.fixed(NOW, ZoneOffset.UTC), "INR");

    static final class Recorder implements LiveHub.Subscriber {
        final List<LiveFrame> frames = new ArrayList<>();
        final List<FraudAlert> alerts = new ArrayList<>();

        @Override public void frame(LiveFrame frame) { frames.add(frame); }
        @Override public void alert(FraudAlert alert) { alerts.add(alert); }
    }

    private static PaymentEventView view(org.apache.avro.generic.GenericRecord event) {
        return PaymentEventView.from(event).orElseThrow();
    }

    @Test
    void framesCountExactlyPerTenantAndSampleAtMostFifty() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        hub.subscribe(new Scope.Merchant(A, false), a);
        hub.subscribe(new Scope.Merchant(B, false), b);

        for (int i = 0; i < 70; i++) {
            Pay p = Pay.of(A, 1_000, NOW);
            hub.onPayment(view(AnalyticsEvents.authorized(p)));
            hub.onPayment(view(AnalyticsEvents.captured(p)));
        }
        hub.onPayment(view(AnalyticsEvents.declinedByFraud(Pay.of(A, 5, NOW))));
        hub.onPayment(view(AnalyticsEvents.authorized(Pay.of(B, 9, NOW))));
        hub.tick();

        LiveFrame frame = a.frames.getFirst();
        assertThat(frame.counters().attempts()).isEqualTo(71);
        assertThat(frame.counters().approved()).isEqualTo(70);
        assertThat(frame.counters().fraudDeclined()).isEqualTo(1);
        assertThat(frame.counters().capturedAmount()).isEqualTo(70_000);
        assertThat(frame.sample()).hasSize(LiveHub.SAMPLE_SIZE).allSatisfy(r -> assertThat(r.merchantId()).isEqualTo(A));
        assertThat(frame.sampled()).isTrue();
        assertThat(b.frames.getFirst().counters().attempts()).isEqualTo(1);

        hub.tick(); // the next window starts empty
        assertThat(a.frames.get(1).counters().attempts()).isZero();
        assertThat(a.frames.get(1).sampled()).isFalse();
    }

    @Test
    void alertsArePushedImmediatelyToTheTenantAndToPlatformViewers() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        Recorder ops = new Recorder();
        hub.subscribe(new Scope.Merchant(A, false), a);
        hub.subscribe(new Scope.Merchant(B, false), b);
        hub.subscribe(new Scope.Platform(), ops);

        hub.onFraudDecision(FraudDecisionView.from(AnalyticsEvents.fraudDecision(Pay.of(A, 1, NOW).withScore(91), FraudDecision.DECLINE,
                List.of("velocity_cards_per_ip_10m"))).orElseThrow());
        hub.onFraudDecision(FraudDecisionView.from(AnalyticsEvents.fraudDecision(Pay.of(A, 1, NOW).withScore(12), FraudDecision.APPROVE,
                List.of())).orElseThrow());

        assertThat(a.alerts).singleElement().satisfies(x -> {
            assertThat(x.decision()).isEqualTo("decline");
            assertThat(x.paymentId()).startsWith("pay_");
        });
        assertThat(ops.alerts).hasSize(1);
        assertThat(b.alerts).isEmpty();
        assertThat(a.frames).isEmpty(); // no tick yet
    }

    @Test
    void unsubscribedTenantsCostNothing() {
        Recorder a = new Recorder();
        Runnable unsubscribe = hub.subscribe(new Scope.Merchant(A, false), a);
        unsubscribe.run();
        hub.onPayment(view(AnalyticsEvents.authorized(Pay.of(A, 1, NOW))));
        hub.tick();
        assertThat(a.frames).isEmpty();
        assertThat(hub.subscriberCount()).isZero();
    }
}
