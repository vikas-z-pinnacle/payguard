package com.payguard.fraud.domain;

import java.util.List;
import java.util.Optional;

/**
 * The rule set. Each rule adds points with a reason code; the score is the capped sum.
 * Thresholds are deliberately simple and explainable; they are tuned from the
 * FraudDecisionMade stream (features + outcomes), not hard-wired forever.
 */
public final class Rules {

    private Rules() {}

    public record Reason(String code, int points, String detail) {}

    @FunctionalInterface
    public interface Rule {
        Optional<Reason> evaluate(ScoringInput in, VelocityFeatures f);
    }

    public static List<Rule> standard() {
        return List.of(
                Rules::cardsPerIp10m,
                Rules::cardAttempts60m,
                Rules::ipsPerCard24h,
                Rules::cardsPerDevice24h,
                Rules::cardsPerEmail24h,
                Rules::ipCountryMismatch,
                Rules::billingCountryMismatch,
                Rules::prepaidHighAmount,
                Rules::newCardHighAmount);
    }

    /** Card testing: many different cards from one IP within 10 minutes. */
    static Optional<Reason> cardsPerIp10m(ScoringInput in, VelocityFeatures f) {
        if (f.ip() == null) return Optional.empty();
        long n = f.ip().distinct();
        if (n >= 5) return reason("velocity_cards_per_ip_10m", 45, n + " cards from this IP in 10 min");
        if (n >= 3) return reason("velocity_cards_per_ip_10m", 25, n + " cards from this IP in 10 min");
        return Optional.empty();
    }

    static Optional<Reason> cardAttempts60m(ScoringInput in, VelocityFeatures f) {
        if (f.card() == null) return Optional.empty();
        long n = f.card().count60m();
        if (n >= 10) return reason("velocity_card_attempts_60m", 40, n + " attempts with this card in 60 min");
        if (n >= 5) return reason("velocity_card_attempts_60m", 20, n + " attempts with this card in 60 min");
        return Optional.empty();
    }

    static Optional<Reason> ipsPerCard24h(ScoringInput in, VelocityFeatures f) {
        if (f.card() == null || f.card().distinct() < 4) return Optional.empty();
        return reason("velocity_ips_per_card_24h", 20, f.card().distinct() + " IPs used this card in 24 h");
    }

    static Optional<Reason> cardsPerDevice24h(ScoringInput in, VelocityFeatures f) {
        if (f.device() == null || f.device().distinct() < 4) return Optional.empty();
        return reason("velocity_cards_per_device_24h", 25, f.device().distinct() + " cards on this device in 24 h");
    }

    static Optional<Reason> cardsPerEmail24h(ScoringInput in, VelocityFeatures f) {
        if (f.email() == null || f.email().distinct() < 3) return Optional.empty();
        return reason("velocity_cards_per_email_24h", 20, f.email().distinct() + " cards for this customer in 24 h");
    }

    static Optional<Reason> ipCountryMismatch(ScoringInput in, VelocityFeatures f) {
        String cardCountry = in.card().country();
        if (in.ipCountry() == null || cardCountry == null || in.ipCountry().equals(cardCountry)) return Optional.empty();
        return reason("country_mismatch", 15, "IP country " + in.ipCountry() + " differs from card country " + cardCountry);
    }

    static Optional<Reason> billingCountryMismatch(ScoringInput in, VelocityFeatures f) {
        String cardCountry = in.card().country();
        if (in.billingCountry() == null || cardCountry == null || in.billingCountry().equals(cardCountry)) return Optional.empty();
        return reason("billing_country_mismatch", 10, "Billing country differs from card country");
    }

    static Optional<Reason> prepaidHighAmount(ScoringInput in, VelocityFeatures f) {
        if (!"prepaid".equals(in.card().funding()) || in.amountMinor() < 100_000) return Optional.empty();
        return reason("prepaid_high_amount", 15, "High amount on a prepaid card");
    }

    /** First sighting of a card (count includes this attempt) combined with a large amount. */
    static Optional<Reason> newCardHighAmount(ScoringInput in, VelocityFeatures f) {
        if (f.card() == null || f.card().count24h() > 1 || in.amountMinor() < 200_000) return Optional.empty();
        return reason("high_amount_new_card", 20, "Large amount on a card not seen in 24 h");
    }

    private static Optional<Reason> reason(String code, int points, String detail) {
        return Optional.of(new Reason(code, points, detail));
    }
}
