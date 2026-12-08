package com.payguard.gateway.api;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Nonce replay check and per-key rate limit, both in redis-core, both fail-open (ADR-0008):
 * <ul>
 *   <li>nonce: if Redis is down, POST replays are still blocked by idempotency keys and GET replays reveal nothing new;</li>
 *   <li>rate limit: if Redis is down, an in-process bucket per pod enforces the merchant's limit ÷ pod count.</li>
 * </ul>
 */
public class RedisGuards {

    private static final Logger log = LoggerFactory.getLogger(RedisGuards.class);
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static final RedisScript<List<Long>> TOKEN_BUCKET =
            (RedisScript) RedisScript.of(new ClassPathResource("lua/token_bucket.lua"), List.class);

    public record Decision(boolean allowed, long limit, long remaining, long retryAfterMillis) {}

    private final StringRedisTemplate redis;
    private final int podCount;
    private final Map<String, LocalBucket> local = new ConcurrentHashMap<>();

    public RedisGuards(StringRedisTemplate redis, int podCount) {
        this.redis = redis;
        this.podCount = podCount;
    }

    /** @return false if the nonce was already used for this key within 10 minutes */
    public boolean firstUseOfNonce(String keyId, String nonce) {
        try {
            Boolean fresh = redis.opsForValue().setIfAbsent("nonce:{" + keyId + "}:" + nonce, "1", Duration.ofSeconds(600));
            return fresh == null || fresh;
        } catch (RuntimeException e) {
            log.warn("Nonce store unavailable, skipping replay check: {}", e.toString());
            return true;
        }
    }

    /** Token bucket: sustained {@code perSecond}, burst 2x (MerchantState.rate_limit_per_second). */
    public Decision take(String keyId, String rateClass, int perSecond) {
        long capacity = 2L * perSecond;
        try {
            List<Long> r = redis.execute(TOKEN_BUCKET, List.of("rl:{" + keyId + "}:" + rateClass),
                    Long.toString(capacity), Integer.toString(perSecond), "1");
            if (r == null || r.size() < 3) throw new IllegalStateException("unexpected token bucket reply");
            return new Decision(r.get(0) == 1L, capacity, r.get(1), r.get(2));
        } catch (RuntimeException e) {
            log.warn("Rate limiter unavailable, using the per-pod bucket: {}", e.toString());
            double podRate = Math.max(1.0, (double) perSecond / podCount);
            return local.computeIfAbsent(keyId + ":" + rateClass, k -> new LocalBucket()).take(2 * podRate, podRate);
        }
    }

    /** In-process fallback bucket. */
    static final class LocalBucket {
        private double tokens = -1;
        private long last = System.nanoTime();

        synchronized Decision take(double capacity, double rate) {
            long now = System.nanoTime();
            if (tokens < 0) tokens = capacity;
            tokens = Math.min(capacity, tokens + (now - last) / 1e9 * rate);
            last = now;
            if (tokens >= 1) {
                tokens -= 1;
                return new Decision(true, (long) capacity, (long) tokens, 0);
            }
            return new Decision(false, (long) capacity, 0, (long) Math.ceil((1 - tokens) * 1000 / rate));
        }
    }
}
