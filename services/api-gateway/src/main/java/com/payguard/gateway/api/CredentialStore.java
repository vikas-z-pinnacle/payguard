package com.payguard.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * API-key credentials from merchant-service (internal API), cached in memory for at most 5 minutes
 * (contract: never longer) and dropped immediately when MerchantState lists the key as revoked or
 * the merchant changes. Unknown keys are cached negatively for 30 s so random key ids can't
 * hammer merchant-service. The secret never leaves this class except into the HMAC check.
 */
public class CredentialStore {

    public record Credentials(String keyId, UUID merchantId, String mode, Set<String> scopes, String status, String secret,
                              Instant expiresAt, String merchantStatus, int rateLimitPerSecond) {
        public boolean usable(Instant now) {
            return "ACTIVE".equals(status) && (expiresAt == null || expiresAt.isAfter(now));
        }
    }

    /** merchant-service could not be reached and nothing is cached: the gateway answers 503. */
    public static class Unavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unavailable(String message) {
            super(message);
        }
    }

    private static final Optional<Credentials> UNKNOWN = Optional.empty();

    private final RestClient http;
    private final ObjectMapper json = new ObjectMapper();
    private final Cache<String, Optional<Credentials>> cache;
    private final Cache<String, Optional<Credentials>> negative;

    public CredentialStore(String merchantServiceUrl, Duration timeout, Duration ttl) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build());
        factory.setReadTimeout(timeout);
        this.http = RestClient.builder().baseUrl(merchantServiceUrl).requestFactory(factory).build();
        this.cache = Caffeine.newBuilder().expireAfterWrite(ttl).maximumSize(200_000).build();
        this.negative = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(30)).maximumSize(100_000).build();
    }

    public Optional<Credentials> find(String keyId) {
        Optional<Credentials> cached = cache.getIfPresent(keyId);
        if (cached != null) return cached;
        if (negative.getIfPresent(keyId) != null) return UNKNOWN;
        Optional<Credentials> loaded = fetch(keyId);
        (loaded.isPresent() ? cache : negative).put(keyId, loaded);
        return loaded;
    }

    /** Revocation or merchant change (status, rate limit): refetch on next use. */
    public void invalidate(UUID merchantId, List<String> revokedKeyIds) {
        revokedKeyIds.forEach(cache::invalidate);
        List<String> ofMerchant = new ArrayList<>();
        cache.asMap().forEach((k, v) -> {
            if (v.isPresent() && v.get().merchantId().equals(merchantId)) ofMerchant.add(k);
        });
        ofMerchant.forEach(cache::invalidate);
    }

    private Optional<Credentials> fetch(String keyId) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) sleepJittered(attempt);
            try {
                return http.get().uri("/internal/v1/api-keys/{id}/credentials", keyId)
                        .exchange((req, res) -> {
                            int status = res.getStatusCode().value();
                            if (status == 404) return UNKNOWN;
                            if (status != 200) throw new IllegalStateException("merchant-service answered HTTP " + status);
                            JsonNode b = json.readTree(res.getBody());
                            Set<String> scopes = new java.util.HashSet<>();
                            b.get("scopes").forEach(s -> scopes.add(s.asText()));
                            return Optional.of(new Credentials(b.get("key_id").asText(), UUID.fromString(b.get("merchant_id").asText()),
                                    b.get("mode").asText(), Set.copyOf(scopes), b.get("status").asText(), b.get("secret").asText(),
                                    b.path("expires_at").isTextual() ? Instant.parse(b.get("expires_at").asText()) : null,
                                    b.get("merchant_status").asText(), b.get("rate_limit_per_second").asInt()));
                        });
            } catch (RuntimeException e) {
                last = e;
            }
        }
        throw new Unavailable("Credential lookup failed: " + (last == null ? "" : last.getMessage()));
    }

    private static void sleepJittered(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong((50L << attempt) + 1));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
