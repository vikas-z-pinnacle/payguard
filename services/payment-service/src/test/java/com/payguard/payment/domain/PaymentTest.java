package com.payguard.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payguard.payment.domain.PaymentTypes.AcquirerResult;
import com.payguard.payment.domain.PaymentTypes.CaptureMethod;
import com.payguard.payment.domain.PaymentTypes.Card;
import com.payguard.payment.domain.PaymentTypes.FallbackMode;
import com.payguard.payment.domain.PaymentTypes.FraudDecision;
import com.payguard.payment.domain.PaymentTypes.FraudOutcome;
import com.payguard.payment.domain.PaymentTypes.MerchantConfig;
import com.payguard.payment.domain.PaymentTypes.MerchantStatus;
import com.payguard.payment.domain.PaymentTypes.PaymentEvent;
import com.payguard.payment.domain.PaymentTypes.Shopper;
import com.payguard.payment.domain.PaymentTypes.Status;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final FraudOutcome APPROVE = new FraudOutcome(FraudDecision.APPROVE, 10, List.of(), false, false, "m1");

    private static Payment.Details details(CaptureMethod method) {
        return new Payment.Details(UUID.randomUUID(), UUID.randomUUID(), "key", method, 10_000, "INR",
                new Card("tok", "fp", "visa", "424242", "4242", 12, 2030, "IN", "credit"),
                new Shopper(null, null, null, null, null, null, null), null, null, Map.of(), NOW);
    }

    private static Payment captured() {
        Payment p = Payment.startAuthorization(details(CaptureMethod.AUTOMATIC), APPROVE);
        p.applyAuthorization(new AcquirerResult.Approved("acq"), NOW);
        p.drainEvents();
        return p;
    }

    @Test
    void automaticCaptureEmitsOutcomeThenCapture() {
        Payment p = Payment.startAuthorization(details(CaptureMethod.AUTOMATIC), APPROVE);
        p.applyAuthorization(new AcquirerResult.Approved("acq_1"), NOW);
        assertThat(p.status()).isEqualTo(Status.CAPTURED);
        assertThat(p.capturedMinor()).isEqualTo(10_000);
        assertThat(p.drainEvents()).containsExactly(new PaymentEvent.Authorized(), new PaymentEvent.Captured(10_000));
        assertThat(p.drainTransitions()).extracting(t -> t.to()).containsExactly(Status.AUTHORIZING, Status.CAPTURED);
    }

    @Test
    void reviewDecisionHoldsCaptureUntilApproved() {
        FraudOutcome review = new FraudOutcome(FraudDecision.REVIEW, 70, List.of("x"), false, false, "m1");
        Payment p = Payment.startAuthorization(details(CaptureMethod.AUTOMATIC), review);
        p.applyAuthorization(new AcquirerResult.Approved("acq"), NOW);
        assertThat(p.status()).isEqualTo(Status.REQUIRES_REVIEW);
        assertThat(p.capturedMinor()).isZero();
        p.approveReview(NOW);
        assertThat(p.status()).isEqualTo(Status.CAPTURED);
    }

    @Test
    void unknownAcquirerOutcomeLeavesTheWriteAheadRecordForRecovery() {
        Payment p = Payment.startAuthorization(details(CaptureMethod.AUTOMATIC), APPROVE);
        p.drainTransitions();
        p.applyAuthorization(new AcquirerResult.Unknown(), NOW);
        assertThat(p.status()).isEqualTo(Status.AUTHORIZING);
        assertThat(p.drainEvents()).isEmpty();
    }

    @Test
    void manualCaptureSupportsPartialCaptureButNotMoreThanAuthorized() {
        Payment p = Payment.startAuthorization(details(CaptureMethod.MANUAL), APPROVE);
        p.applyAuthorization(new AcquirerResult.Approved("acq"), NOW);
        assertThat(p.status()).isEqualTo(Status.AUTHORIZED);
        assertThatThrownBy(() -> p.capture(10_001, NOW)).hasMessageContaining("authorized amount");
        p.capture(6_000, NOW);
        assertThat(p.capturedMinor()).isEqualTo(6_000);
        assertThatThrownBy(() -> p.capture(1, NOW)).isInstanceOf(PaymentTypes.DomainException.class);
    }

    @Test
    void refundsCanNeverExceedTheCapturedAmount() {
        Payment p = captured();
        p.reserveRefund(3_000, NOW);
        assertThat(p.status()).isEqualTo(Status.PARTIALLY_REFUNDED);
        assertThatThrownBy(() -> p.reserveRefund(7_001, NOW))
                .isInstanceOf(PaymentTypes.DomainException.class).hasMessageContaining("refundable amount (7000)");
        p.reserveRefund(7_000, NOW);
        assertThat(p.status()).isEqualTo(Status.REFUNDED);
        p.refundFailed(UUID.randomUUID(), 7_000, "refund_declined", NOW);
        assertThat(p.status()).isEqualTo(Status.PARTIALLY_REFUNDED);
        assertThat(p.refundableMinor()).isEqualTo(7_000);
    }

    @Test
    void terminalStatesRejectFurtherTransitions() {
        Payment declined = Payment.declinedByFraud(details(CaptureMethod.AUTOMATIC),
                new FraudOutcome(FraudDecision.DECLINE, 95, List.of(), false, false, "m"), "fraud_declined");
        assertThat(declined.drainEvents()).containsExactly(new PaymentEvent.Declined(true, "fraud_declined"));
        assertThatThrownBy(() -> declined.cancel("x", NOW)).hasMessageContaining("canceled");
        Payment p = captured();
        p.reverse("ledger_rejected", NOW);
        assertThat(p.drainEvents()).containsExactly(new PaymentEvent.Reversed("ledger_rejected", 10_000));
        assertThatThrownBy(() -> p.reserveRefund(1, NOW)).isInstanceOf(PaymentTypes.DomainException.class);
    }

    @Test
    void fallbackPolicyFollowsTheMerchantsChoice() {
        MerchantConfig threshold = new MerchantConfig(UUID.randomUUID(), MerchantStatus.ACTIVE, "INR", FallbackMode.THRESHOLD, 20_000, 60, 85, false);
        assertThat(FallbackPolicy.decide(threshold, 20_000).decision()).isEqualTo(FraudDecision.APPROVE);
        assertThat(FallbackPolicy.decide(threshold, 20_001).decision()).isEqualTo(FraudDecision.DECLINE);
        assertThat(FallbackPolicy.decide(threshold, 1).unscored()).isTrue();
        MerchantConfig strict = new MerchantConfig(UUID.randomUUID(), MerchantStatus.ACTIVE, "INR", FallbackMode.DECLINE_ALL, 0, 60, 85, false);
        assertThat(FallbackPolicy.decide(strict, 1).decision()).isEqualTo(FraudDecision.DECLINE);
    }
}
