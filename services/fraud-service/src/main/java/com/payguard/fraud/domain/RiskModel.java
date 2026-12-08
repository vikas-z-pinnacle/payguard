package com.payguard.fraud.domain;

import java.util.OptionalInt;

/**
 * Pluggable ML score (0-100). Production models run behind this port (in-process ONNX or a
 * remote model server with its own timeout); empty means "no opinion", never an error.
 */
public interface RiskModel {

    OptionalInt score(ScoringInput input, VelocityFeatures features);

    String version();

    /**
     * Reference logistic model with fixed, documented weights. It exists so the pipeline,
     * feature logging and blending are exercised end to end before a trained model is plugged in.
     */
    final class Logistic implements RiskModel {

        @Override
        public OptionalInt score(ScoringInput in, VelocityFeatures f) {
            double z = -4.0;
            z += 0.35 * Math.log1p(in.amountMinor() / 100.0);
            // Velocity features include the current attempt: weight only PRIOR activity, otherwise
            // every ordinary first payment would start at a ~20 risk score.
            if (f.card() != null) z += 0.25 * prior(f.card().count60m(), 20);
            if (f.ip() != null) z += 0.60 * prior(f.ip().distinct(), 10);
            if (f.device() != null) z += 0.40 * prior(f.device().distinct(), 10);
            if (in.ipCountry() != null && in.card().country() != null && !in.ipCountry().equals(in.card().country())) z += 1.2;
            if ("prepaid".equals(in.card().funding())) z += 0.6;
            double probability = 1.0 / (1.0 + Math.exp(-z));
            return OptionalInt.of((int) Math.round(probability * 100));
        }

        private static long prior(long countIncludingCurrent, long cap) {
            return Math.min(Math.max(0, countIncludingCurrent - 1), cap);
        }

        @Override
        public String version() {
            return "logistic-reference-1";
        }
    }
}
