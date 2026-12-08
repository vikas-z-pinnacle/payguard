package com.payguard.merchant.domain;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Merchant aggregate and value types. Plain Java; validation lives here, not in controllers. */
public final class MerchantTypes {

    private MerchantTypes() {}

    public enum Status { ACTIVE, SUSPENDED, FROZEN, CLOSED }

    public enum FallbackMode { THRESHOLD, ALLOW_ALL, DECLINE_ALL }

    public enum Role { MERCHANT_ADMIN, MERCHANT_DEVELOPER, MERCHANT_ANALYST }

    /** A rule was violated; {@code code} is the stable API error code. */
    public static class DomainException extends RuntimeException {
        private final String code;

        public DomainException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    public record FraudPolicy(FallbackMode fallbackMode, long fallbackThresholdMinor, int reviewScore, int declineScore) {
        public FraudPolicy {
            if (fallbackMode == null) throw new DomainException("invalid_fraud_policy", "fallback_mode is required.");
            if (fallbackThresholdMinor < 0) throw new DomainException("invalid_fraud_policy", "fallback_threshold must be >= 0.");
            if (reviewScore < 0 || reviewScore > 100 || declineScore < 0 || declineScore > 100) {
                throw new DomainException("invalid_fraud_policy", "Scores must be between 0 and 100.");
            }
            if (reviewScore >= declineScore) throw new DomainException("invalid_fraud_policy", "review_score must be below decline_score.");
        }

        public static final FraudPolicy DEFAULT = new FraudPolicy(FallbackMode.THRESHOLD, 20_000, 60, 85);
    }

    private static final Pattern COUNTRY = Pattern.compile("^[A-Z]{2}$");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern MCC = Pattern.compile("^[0-9]{4}$");

    /**
     * Allowed status changes. CLOSED is terminal; FROZEN (fraud/compliance hold: no payouts, no
     * new payments) and SUSPENDED (no API access) can return to ACTIVE.
     */
    private static final Map<Status, Set<Status>> TRANSITIONS = Map.of(
            Status.ACTIVE, Set.of(Status.SUSPENDED, Status.FROZEN, Status.CLOSED),
            Status.SUSPENDED, Set.of(Status.ACTIVE, Status.FROZEN, Status.CLOSED),
            Status.FROZEN, Set.of(Status.ACTIVE, Status.SUSPENDED, Status.CLOSED),
            Status.CLOSED, Set.of());

    public record Merchant(UUID id, String legalName, String displayName, String country, String defaultCurrency, String mcc,
                           String website, Status status, FraudPolicy fraudPolicy, boolean payoutsEnabled, int rateLimitPerSecond,
                           int version, Instant createdAt, Instant updatedAt) {

        public Merchant {
            requireText(legalName, "legal_name", 200);
            requireText(displayName, "display_name", 100);
            if (country == null || !COUNTRY.matcher(country).matches()) throw new DomainException("invalid_country", "country must be ISO 3166-1 alpha-2.");
            if (defaultCurrency == null || !CURRENCY.matcher(defaultCurrency).matches()) throw new DomainException("invalid_currency", "default_currency must be ISO 4217.");
            if (mcc == null || !MCC.matcher(mcc).matches()) throw new DomainException("invalid_mcc", "mcc must be 4 digits.");
            if (rateLimitPerSecond < 1 || rateLimitPerSecond > 5_000) throw new DomainException("invalid_rate_limit", "rate limit must be 1..5000.");
        }

        public static Merchant create(UUID id, String legalName, String displayName, String country, String currency, String mcc,
                                      String website, Instant now) {
            return new Merchant(id, legalName, displayName, country, currency, mcc, website, Status.ACTIVE, FraudPolicy.DEFAULT,
                    false, 100, 0, now, now);
        }

        public Merchant withSettings(String newDisplayName, FraudPolicy newPolicy, Instant now) {
            requireOpen();
            return new Merchant(id, legalName, newDisplayName, country, defaultCurrency, mcc, website, status, newPolicy,
                    payoutsEnabled, rateLimitPerSecond, version, createdAt, now);
        }

        public Merchant withStatus(Status next, Instant now) {
            if (next == status) return this;
            if (!TRANSITIONS.get(status).contains(next)) {
                throw new DomainException("invalid_status_transition", "Cannot change status from " + status + " to " + next + ".");
            }
            return new Merchant(id, legalName, displayName, country, defaultCurrency, mcc, website, next, fraudPolicy,
                    payoutsEnabled, rateLimitPerSecond, version, createdAt, now);
        }

        public Merchant withPayoutsEnabled(boolean enabled, Instant now) {
            requireOpen();
            return new Merchant(id, legalName, displayName, country, defaultCurrency, mcc, website, status, fraudPolicy,
                    enabled, rateLimitPerSecond, version, createdAt, now);
        }

        private void requireOpen() {
            if (status == Status.CLOSED) throw new DomainException("merchant_closed", "This merchant is closed.");
        }
    }

    public record BankAccount(UUID id, UUID merchantId, String country, String currency, String last4, String routingCode,
                              String status, Instant createdAt) {

        private static final Pattern ACCOUNT = Pattern.compile("^[0-9A-Z]{6,34}$");
        private static final Pattern ROUTING = Pattern.compile("^[0-9A-Z]{4,20}$");

        /** Validates raw details before they are sealed; returns the last 4 for display. */
        public static String validate(String country, String currency, String holderName, String accountNumber, String routingCode) {
            if (country == null || !COUNTRY.matcher(country).matches()) throw new DomainException("invalid_country", "country must be ISO 3166-1 alpha-2.");
            if (currency == null || !CURRENCY.matcher(currency).matches()) throw new DomainException("invalid_currency", "currency must be ISO 4217.");
            requireText(holderName, "holder_name", 140);
            if (accountNumber == null || !ACCOUNT.matcher(accountNumber).matches()) {
                throw new DomainException("invalid_account_number", "account_number must be 6-34 letters or digits.");
            }
            if (routingCode == null || !ROUTING.matcher(routingCode).matches()) {
                throw new DomainException("invalid_routing_code", "routing_code must be 4-20 letters or digits.");
            }
            return accountNumber.substring(accountNumber.length() - 4);
        }
    }

    static void requireText(String value, String field, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new DomainException("invalid_" + field, field + " is required (max " + max + " characters).");
        }
    }
}
