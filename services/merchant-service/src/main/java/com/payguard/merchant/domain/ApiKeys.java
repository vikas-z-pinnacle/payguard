package com.payguard.merchant.domain;

import com.payguard.merchant.domain.MerchantTypes.DomainException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** HMAC API keys (ADR-0013 §2). The secret exists in plaintext only at creation and inside merchant-service. */
public final class ApiKeys {

    public static final Set<String> SCOPES = Set.of("payments:write", "refunds:write", "payouts:write", "read");
    private static final String BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private ApiKeys() {}

    public enum Mode { live, test }

    public enum Status { ACTIVE, REVOKED, EXPIRED }

    public record ApiKey(String id, UUID merchantId, Mode mode, List<String> scopes, String secretHint, Status status,
                         String description, String createdBy, Instant createdAt, Instant expiresAt, Instant revokedAt, int version) {

        /** Status as callers should see it: an ACTIVE key past its expiry is EXPIRED. */
        public Status effectiveStatus(Instant now) {
            if (status == Status.ACTIVE && expiresAt != null && !expiresAt.isAfter(now)) return Status.EXPIRED;
            return status;
        }

        public ApiKey revoke(Instant now) {
            if (status == Status.REVOKED) return this;
            return new ApiKey(id, merchantId, mode, scopes, secretHint, Status.REVOKED, description, createdBy, createdAt, expiresAt, now, version);
        }
    }

    /** A new key and its one-time plaintext secret. */
    public record Issued(ApiKey key, String secret) {}

    public static Issued issue(UUID merchantId, Mode mode, List<String> scopes, String description, Instant expiresAt, String createdBy,
                               Instant now, SecureRandom random) {
        if (mode == null) throw new DomainException("invalid_mode", "mode must be live or test.");
        if (scopes == null || scopes.isEmpty() || !SCOPES.containsAll(scopes)) {
            throw new DomainException("invalid_scopes", "scopes must be a non-empty subset of " + SCOPES + ".");
        }
        if (description != null && description.length() > 200) throw new DomainException("invalid_description", "description: max 200 characters.");
        if (expiresAt != null && !expiresAt.isAfter(now)) throw new DomainException("invalid_expires_at", "expires_at must be in the future.");
        String secret = secret(random);
        String id = "pk_" + mode + "_" + base62(random, 24);
        ApiKey key = new ApiKey(id, merchantId, mode, List.copyOf(scopes.stream().distinct().sorted().toList()),
                secret.substring(secret.length() - 4), Status.ACTIVE, description, createdBy, now, expiresAt, null, 0);
        return new Issued(key, secret);
    }

    /** 256 random bits, base64url. The HMAC key is the UTF-8 bytes of this string. */
    public static String secret(SecureRandom random) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return "sk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String base62(SecureRandom random, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) sb.append(BASE62.charAt(random.nextInt(BASE62.length())));
        return sb.toString();
    }
}
