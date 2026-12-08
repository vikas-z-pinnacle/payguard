package com.payguard.notification.domain;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Retry schedule, endpoint circuit breaker and the merchant-facing signature (ADR-0006, ADR-0013 §8). */
public final class DeliveryRules {

    /** Delay before attempt n+1 (n = attempts made). Deliveries stop 72 h after the event. */
    static final List<Duration> BACKOFF = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30),
            Duration.ofHours(2), Duration.ofHours(6), Duration.ofHours(12), Duration.ofHours(24));
    public static final Duration MAX_AGE = Duration.ofHours(72);
    /** Consecutive failures before an endpoint's circuit opens. */
    public static final int CIRCUIT_THRESHOLD = 5;
    public static final Duration MAX_CIRCUIT_OPEN = Duration.ofHours(1);

    private DeliveryRules() {}

    /**
     * @param attemptsMade attempts so far, including the one that just failed
     * @return when to try again (±10% jitter so a recovered endpoint isn't hit by a synchronized
     *         wave), or empty when the delivery is exhausted
     */
    public static Optional<Instant> nextAttempt(int attemptsMade, Instant eventCreatedAt, Instant now) {
        Duration base = BACKOFF.get(Math.min(attemptsMade - 1, BACKOFF.size() - 1));
        long jitterMillis = (long) (base.toMillis() * (ThreadLocalRandom.current().nextDouble(0.2) - 0.1));
        Instant next = now.plus(base).plusMillis(jitterMillis);
        return next.isAfter(eventCreatedAt.plus(MAX_AGE)) ? Optional.empty() : Optional.of(next);
    }

    /** Circuit open time after {@code consecutiveFailures}: 1, 2, 4 ... minutes, capped at 1 h. */
    public static Optional<Duration> circuitOpenFor(int consecutiveFailures) {
        if (consecutiveFailures < CIRCUIT_THRESHOLD) return Optional.empty();
        int exponent = Math.min(consecutiveFailures - CIRCUIT_THRESHOLD, 6);
        Duration d = Duration.ofMinutes(1L << exponent);
        return Optional.of(d.compareTo(MAX_CIRCUIT_OPEN) > 0 ? MAX_CIRCUIT_OPEN : d);
    }

    public static boolean success(Integer httpStatus) {
        return httpStatus != null && httpStatus >= 200 && httpStatus < 300;
    }

    /**
     * {@code PayGuard-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + body)>}, with one
     * {@code v1} per active secret (two during a rotation overlap).
     */
    public static String signature(long unixSeconds, byte[] body, List<String> secrets) {
        StringBuilder header = new StringBuilder("t=").append(unixSeconds);
        byte[] prefix = (unixSeconds + ".").getBytes(StandardCharsets.UTF_8);
        for (String secret : secrets) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                mac.update(prefix);
                header.append(",v1=").append(HexFormat.of().formatHex(mac.doFinal(body)));
            } catch (NoSuchAlgorithmException | InvalidKeyException e) {
                throw new IllegalStateException(e);
            }
        }
        return header.toString();
    }
}
