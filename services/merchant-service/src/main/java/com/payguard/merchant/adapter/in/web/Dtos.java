package com.payguard.merchant.adapter.in.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.payguard.merchant.domain.ApiKeys.ApiKey;
import com.payguard.merchant.domain.MerchantTypes.BankAccount;
import com.payguard.merchant.domain.MerchantTypes.DomainException;
import com.payguard.merchant.domain.MerchantTypes.Merchant;
import com.payguard.merchant.domain.WebhookEndpoints.WebhookEndpoint;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Response shapes of contracts/openapi/dashboard/dashboard-v1.yaml and request parsing (strict: unknown fields are rejected). */
final class Dtos {

    private Dtos() {}

    record FraudPolicyDto(String fallbackMode, long fallbackThreshold, int reviewScore, int declineScore) {}

    record MerchantSettings(UUID merchantId, String displayName, String country, String defaultCurrency, String status,
                            FraudPolicyDto fraudPolicy, boolean payoutsEnabled, String version) {
        static MerchantSettings of(Merchant m) {
            return new MerchantSettings(m.id(), m.displayName(), m.country(), m.defaultCurrency(), lower(m.status().name()),
                    new FraudPolicyDto(lower(m.fraudPolicy().fallbackMode().name()), m.fraudPolicy().fallbackThresholdMinor(),
                            m.fraudPolicy().reviewScore(), m.fraudPolicy().declineScore()),
                    m.payoutsEnabled(), Integer.toString(m.version()));
        }
    }

    record ApiKeyDto(String keyId, String mode, List<String> scopes, String status, String secretHint, String description,
                     Instant createdAt, Instant expiresAt) {
        static ApiKeyDto of(ApiKey k, Instant now) {
            return new ApiKeyDto(k.id(), k.mode().name(), k.scopes(), lower(k.effectiveStatus(now).name()), k.secretHint(),
                    k.description(), k.createdAt(), k.expiresAt());
        }
    }

    record CreatedApiKey(String keyId, String mode, List<String> scopes, String status, String secretHint, String description,
                         Instant createdAt, Instant expiresAt, String secret) {}

    record WebhookEndpointDto(UUID endpointId, String url, List<String> enabledEvents, String status, String description, Instant createdAt) {
        static WebhookEndpointDto of(WebhookEndpoint e) {
            return new WebhookEndpointDto(e.id(), e.url(), e.enabledEvents(), lower(e.status().name()), e.description(), e.createdAt());
        }
    }

    record CreatedWebhookEndpoint(UUID endpointId, String url, List<String> enabledEvents, String status, String description,
                                  Instant createdAt, String signingSecret) {}

    record RotatedSecret(String signingSecret, Instant previousSecretExpiresAt) {}

    record BankAccountDto(UUID bankAccountId, String country, String currency, String last4, String status, Instant createdAt) {
        static BankAccountDto of(BankAccount a) {
            return new BankAccountDto(a.id(), a.country(), a.currency(), a.last4(), lower(a.status()), a.createdAt());
        }
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    // ---- request parsing -----------------------------------------------------------------

    static void allowOnly(JsonNode body, Set<String> fields) {
        if (body == null || !body.isObject()) throw new DomainException("malformed_request", "The body must be a JSON object.");
        for (Iterator<String> it = body.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            if (!fields.contains(f)) throw new DomainException("unknown_field", "Unknown field '" + f + "'.");
        }
    }

    static String text(JsonNode body, String field, boolean required) {
        JsonNode n = body.get(field);
        if (n == null || n.isNull()) {
            if (required) throw new DomainException("invalid_" + field, field + " is required.");
            return null;
        }
        if (!n.isTextual()) throw new DomainException("invalid_" + field, field + " must be a string.");
        return n.asText();
    }

    static Long integer(JsonNode body, String field) {
        JsonNode n = body.get(field);
        if (n == null || n.isNull()) return null;
        if (!n.isIntegralNumber()) throw new DomainException("invalid_" + field, field + " must be an integer.");
        return n.asLong();
    }

    static List<String> strings(JsonNode body, String field, boolean required) {
        JsonNode n = body.get(field);
        if (n == null || n.isNull()) {
            if (required) throw new DomainException("invalid_" + field, field + " is required.");
            return null;
        }
        if (!n.isArray()) throw new DomainException("invalid_" + field, field + " must be an array of strings.");
        List<String> out = new ArrayList<>();
        for (JsonNode item : n) {
            if (!item.isTextual()) throw new DomainException("invalid_" + field, field + " must be an array of strings.");
            out.add(item.asText());
        }
        return out;
    }

    static Instant instant(JsonNode body, String field) {
        String value = text(body, field, false);
        if (value == null) return null;
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            throw new DomainException("invalid_" + field, field + " must be an RFC 3339 date-time.");
        }
    }

    static UUID uuid(String value, String field) {
        if (value == null) return null;
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new DomainException("invalid_" + field, field + " must be a UUID.");
        }
    }
}
