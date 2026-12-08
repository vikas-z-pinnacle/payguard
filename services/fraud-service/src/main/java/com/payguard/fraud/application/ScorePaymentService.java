package com.payguard.fraud.application;

import com.payguard.fraud.domain.RiskEngine;
import com.payguard.fraud.domain.RiskEngine.Assessment;
import com.payguard.fraud.domain.ScoringInput;
import com.payguard.fraud.domain.VelocityFeatures;

/** Use case: fetch velocity features (degrading on failure), assess, publish, answer. */
public class ScorePaymentService {

    /** Port: velocity lookups. Must never throw; returns degraded features on failure or timeout. */
    public interface VelocityStore {
        VelocityFeatures recordAndFetch(ScoringInput input);
    }

    /** Port: best-effort publication of the decision (analytics, model training). */
    public interface DecisionPublisher {
        void publish(ScoringInput input, VelocityFeatures features, Assessment assessment, long latencyMicros);
    }

    public record Result(Assessment assessment, long latencyMicros) {}

    private final VelocityStore velocity;
    private final RiskEngine engine;
    private final DecisionPublisher publisher;

    public ScorePaymentService(VelocityStore velocity, RiskEngine engine, DecisionPublisher publisher) {
        this.velocity = velocity;
        this.engine = engine;
        this.publisher = publisher;
    }

    public Result score(ScoringInput input) {
        long start = System.nanoTime();
        VelocityFeatures features = velocity.recordAndFetch(input);
        Assessment assessment = engine.assess(input, features);
        long latencyMicros = (System.nanoTime() - start) / 1_000;
        publisher.publish(input, features, assessment, latencyMicros);
        return new Result(assessment, latencyMicros);
    }

    /**
     * Startup warm-up of a caller (payment-service): the same request path and engine, without side effects.
     * Velocity is neither read nor recorded and nothing is published; the result is marked degraded.
     */
    public Result warmUp(ScoringInput input) {
        long start = System.nanoTime();
        Assessment assessment = engine.assess(input, VelocityFeatures.unavailable());
        return new Result(assessment, (System.nanoTime() - start) / 1_000);
    }
}
