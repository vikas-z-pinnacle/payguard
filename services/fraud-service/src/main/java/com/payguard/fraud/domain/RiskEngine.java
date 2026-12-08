package com.payguard.fraud.domain;

import com.payguard.fraud.domain.Rules.Reason;
import com.payguard.fraud.domain.Rules.Rule;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

/** Combines rule points and the model score into a decision. Pure function: no I/O. */
public final class RiskEngine {

    public enum Decision { APPROVE, REVIEW, DECLINE }

    public record Assessment(Decision decision, int score, List<Reason> reasons, boolean degraded, String modelVersion) {}

    private final List<Rule> rules;
    private final RiskModel model;

    public RiskEngine(List<Rule> rules, RiskModel model) {
        this.rules = List.copyOf(rules);
        this.model = model;
    }

    public Assessment assess(ScoringInput input, VelocityFeatures features) {
        List<Reason> reasons = new ArrayList<>();
        for (Rule rule : rules) {
            rule.evaluate(input, features).ifPresent(reasons::add);
        }
        int ruleScore = Math.min(100, reasons.stream().mapToInt(Reason::points).sum());

        // Blend: the higher of rules and model. Conservative and explainable: the model can only
        // raise risk, and when it does, a reason says so.
        int score = ruleScore;
        OptionalInt modelScore = model.score(input, features);
        if (modelScore.isPresent() && modelScore.getAsInt() > ruleScore) {
            score = modelScore.getAsInt();
            if (score >= input.thresholds().reviewScore()) {
                reasons.add(new Reason("ml_score_high", score - ruleScore, "Model score " + score));
            }
        }

        Decision decision = score >= input.thresholds().declineScore() ? Decision.DECLINE
                : score >= input.thresholds().reviewScore() ? Decision.REVIEW
                : Decision.APPROVE;
        return new Assessment(decision, score, List.copyOf(reasons), features.degraded(), model.version());
    }
}
