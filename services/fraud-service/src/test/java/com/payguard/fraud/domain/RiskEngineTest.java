package com.payguard.fraud.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.payguard.fraud.domain.RiskEngine.Decision;
import com.payguard.fraud.domain.Rules.Reason;
import com.payguard.fraud.domain.VelocityFeatures.Entity;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RiskEngineTest {

    private static final RiskModel NO_MODEL = new RiskModel() {
        public OptionalInt score(ScoringInput input, VelocityFeatures features) { return OptionalInt.empty(); }
        public String version() { return "none"; }
    };

    private final RiskEngine rulesOnly = new RiskEngine(Rules.standard(), NO_MODEL);

    private static ScoringInput input(long amount, String ipCountry, String cardCountry, String funding) {
        return new ScoringInput(UUID.randomUUID(), UUID.randomUUID(), amount, "INR",
                new ScoringInput.Card("fp_1", "424242", "visa", cardCountry, funding),
                "email_h", "ip_h", ipCountry, "dev_h", "mobile", cardCountry, new ScoringInput.Thresholds(60, 85));
    }

    private static VelocityFeatures quiet() {
        Entity calm = new Entity(1, 1, 4_999, 1);
        return new VelocityFeatures(new Entity(1, 3, 15_000, 1), calm, calm, calm, false);
    }

    @Test
    void ordinaryPaymentIsApprovedWithoutReasons() {
        var a = rulesOnly.assess(input(4_999, "IN", "IN", "credit"), quiet());
        assertThat(a.decision()).isEqualTo(Decision.APPROVE);
        assertThat(a.score()).isZero();
        assertThat(a.reasons()).isEmpty();
    }

    @Test
    void cardTestingFromOneIpIsDeclined() {
        // 6 different cards from one IP in 10 min, foreign IP, many attempts on this card.
        var f = new VelocityFeatures(new Entity(10, 10, 50_000, 1), new Entity(6, 6, 30_000, 6), null, null, false);
        var a = rulesOnly.assess(input(4_999, "NG", "IN", "credit"), f);
        assertThat(a.decision()).isEqualTo(Decision.DECLINE);
        assertThat(a.reasons()).extracting(Reason::code)
                .contains("velocity_cards_per_ip_10m", "velocity_card_attempts_60m", "country_mismatch");
        assertThat(a.score()).isEqualTo(100);   // 45 + 40 + 15, capped
    }

    @Test
    void mediumRiskGoesToReview() {
        var f = new VelocityFeatures(new Entity(5, 5, 20_000, 1), new Entity(3, 3, 10_000, 3), null, null, false);
        var a = rulesOnly.assess(input(4_999, "IN", "IN", "credit"), f);
        assertThat(a.score()).isEqualTo(45);    // 25 + 20
        assertThat(a.decision()).isEqualTo(Decision.APPROVE);
        var strict = new ScoringInput(UUID.randomUUID(), UUID.randomUUID(), 4_999, "INR",
                new ScoringInput.Card("fp", "424242", "visa", "IN", "credit"), null, "ip", "IN", null, null, null,
                new ScoringInput.Thresholds(40, 80));
        assertThat(rulesOnly.assess(strict, f).decision()).isEqualTo(Decision.REVIEW);
    }

    @Test
    void degradedFeaturesSkipVelocityRulesButKeepStaticRules() {
        var a = rulesOnly.assess(input(150_000, "US", "IN", "prepaid"), VelocityFeatures.unavailable());
        assertThat(a.degraded()).isTrue();
        assertThat(a.reasons()).extracting(Reason::code)
                .containsExactlyInAnyOrder("country_mismatch", "prepaid_high_amount")
                .doesNotContain("velocity_cards_per_ip_10m", "high_amount_new_card");
    }

    @Test
    void modelCanOnlyRaiseRiskAndExplainsItself() {
        RiskModel alarmed = new RiskModel() {
            public OptionalInt score(ScoringInput input, VelocityFeatures features) { return OptionalInt.of(90); }
            public String version() { return "test-model"; }
        };
        var a = new RiskEngine(Rules.standard(), alarmed).assess(input(4_999, "IN", "IN", "credit"), quiet());
        assertThat(a.score()).isEqualTo(90);
        assertThat(a.decision()).isEqualTo(Decision.DECLINE);
        assertThat(a.reasons()).extracting(Reason::code).containsExactly("ml_score_high");
        assertThat(a.modelVersion()).isEqualTo("test-model");

        RiskModel calm = new RiskModel() {
            public OptionalInt score(ScoringInput input, VelocityFeatures features) { return OptionalInt.of(1); }
            public String version() { return "calm"; }
        };
        var f = new VelocityFeatures(new Entity(10, 10, 1, 1), null, null, null, false);
        assertThat(new RiskEngine(Rules.standard(), calm).assess(input(4_999, "IN", "IN", "credit"), f).score())
                .as("a low model score never lowers the rule score").isEqualTo(40);
    }

    @Test
    void referenceModelIsMonotonicInVelocity() {
        var model = new RiskModel.Logistic();
        int calm = model.score(input(4_999, "IN", "IN", "credit"), quiet()).getAsInt();
        var hot = new VelocityFeatures(new Entity(15, 15, 1, 1), new Entity(8, 8, 1, 8), new Entity(1, 1, 1, 6), null, false);
        int risky = model.score(input(4_999, "IN", "IN", "credit"), hot).getAsInt();
        assertThat(calm).isLessThan(20);
        assertThat(risky).isGreaterThan(calm).isGreaterThan(85);
    }
}
