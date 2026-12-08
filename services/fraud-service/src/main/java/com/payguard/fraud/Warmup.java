package com.payguard.fraud;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.fraud.adapter.out.kafka.KafkaDecisionPublisher;
import com.payguard.fraud.adapter.out.redis.RedisVelocityStore;
import com.payguard.fraud.domain.RiskEngine;
import com.payguard.fraud.domain.RiskEngine.Assessment;
import com.payguard.fraud.domain.ScoringInput;
import com.payguard.fraud.domain.VelocityFeatures;
import com.payguard.fraud.adapter.in.web.ScoreController;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Runs the scoring path before the pod reports ready (Spring publishes readiness after all ApplicationRunners).
 * Without it, a fresh pod's first ~100 requests miss payment-service's 150 ms budget (cold JIT, Redis connection,
 * Kafka metadata) and those payments fall back to the merchant's policy: measured in the full-stack journey.
 *
 * <p>Last, it calls its own scoring endpoint in warm-up mode ({@link ScoreController#WARMUP_HEADER}), several requests
 * at a time, so Tomcat, request binding and validation are warm too. The web server is already listening, and
 * readiness is still down, so no real traffic arrives yet.
 *
 * <p>No side effects that matter: velocity writes go to synthetic "warmup" entities (TTL 25 h) and no decision is
 * published. Best effort: a failure is logged and startup continues, since scoring already degrades safely.
 */
class Warmup implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(Warmup.class);
    private static final int VELOCITY_CALLS = 200;
    private static final int METADATA_ATTEMPTS = 20;  // with pauses: up to ~7 s
    private static final int RETRY_ATTEMPTS = 10;
    private static final long RETRY_PAUSE_MS = 250;
    private static final int ENGINE_CALLS = 5_000;
    private static final int HTTP_CALLS = 200;
    private static final int HTTP_CONCURRENCY = 8;

    private final StringRedisTemplate redis;
    private final RedisVelocityStore velocity;
    private final RiskEngine engine;
    private final ObjectMapper json;
    private final ObjectProvider<KafkaTemplate<String, Object>> kafka;
    private final Environment env;

    Warmup(StringRedisTemplate redis, RedisVelocityStore velocity, RiskEngine engine, ObjectMapper json,
            ObjectProvider<KafkaTemplate<String, Object>> kafka, Environment env) {
        this.redis = redis;
        this.velocity = velocity;
        this.engine = engine;
        this.json = json;
        this.kafka = kafka;
        this.env = env;
    }

    @Override
    public void run(ApplicationArguments args) {
        long started = System.nanoTime();
        ScoringInput input = new ScoringInput(UUID.randomUUID(), new UUID(0, 0), 2_500, "INR",
                new ScoringInput.Card("warmup", "424242", "visa", "IN", "credit"),
                "warmup", "warmup", "IN", "warmup", "desktop", "IN", new ScoringInput.Thresholds(65, 90));

        VelocityFeatures features = VelocityFeatures.unavailable();
        if (redisReachable()) {
            for (int i = 0; i < VELOCITY_CALLS; i++) {
                features = velocity.recordAndFetch(input);
            }
        }
        Assessment last = null;
        for (int i = 0; i < ENGINE_CALLS; i++) {
            last = engine.assess(input, features);
        }
        try {
            json.writeValueAsBytes(last);
            json.readTree("{\"payment_id\":\"" + input.paymentId() + "\",\"card\":{\"bin\":\"424242\"}}");
        } catch (Exception e) {
            log.warn("Warm-up JSON step failed: {}", e.toString());
        }
        KafkaTemplate<String, Object> template = kafka.getIfAvailable();
        if (template != null) {
            // Connects the producer and caches topic metadata. Each attempt blocks at most max.block.ms (100 ms) while
            // the fetch carries on in the background, so retry until it lands.
            for (int attempt = 1; attempt <= METADATA_ATTEMPTS; attempt++) {
                try {
                    template.partitionsFor(KafkaDecisionPublisher.TOPIC);
                    break;
                } catch (RuntimeException e) {
                    if (attempt == METADATA_ATTEMPTS) {
                        log.warn("Warm-up could not load metadata for {}: {}", KafkaDecisionPublisher.TOPIC, e.toString());
                    } else {
                        pause();
                    }
                }
            }
        }
        int httpFailures = warmHttpPath();
        log.info("Warm-up done in {} ms (velocity {}, http {})", (System.nanoTime() - started) / 1_000_000,
                features.degraded() ? "degraded" : "ok", httpFailures == 0 ? "ok" : httpFailures + " failed");
    }

    /** Own endpoint, warm-up mode, {@value #HTTP_CONCURRENCY} at a time. Returns the number of failed calls (-1: no server). */
    private int warmHttpPath() {
        Integer port = env.getProperty("local.server.port", Integer.class);
        if (port == null) return -1; // no web server (mock environment)
        String body = """
                {"payment_id":"%s","merchant_id":"00000000-0000-0000-0000-000000000000","amount":2500,"currency":"INR",
                 "card":{"fingerprint":"warmup","bin":"424242","brand":"visa","country":"IN","funding":"credit"},
                 "ip_country":"IN","billing_country":"IN","merchant_policy":{"review_score":65,"decline_score":90}}""";
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();
        AtomicInteger failures = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(HTTP_CONCURRENCY, Thread.ofVirtual().factory())) {
            for (int i = 0; i < HTTP_CALLS; i++) {
                pool.execute(() -> {
                    HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/v1/scores"))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/json")
                            .header(ScoreController.WARMUP_HEADER, "true")
                            .POST(HttpRequest.BodyPublishers.ofString(body.formatted(UUID.randomUUID())))
                            .build();
                    try {
                        if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() != 200) failures.incrementAndGet();
                    } catch (Exception e) {
                        failures.incrementAndGet();
                    }
                });
            }
        }
        client.close();
        return failures.get();
    }

    /** Opens the shared connection outside the 40 ms scoring deadline; the first command may exceed the 50 ms timeout. */
    private boolean redisReachable() {
        for (int attempt = 1; attempt <= RETRY_ATTEMPTS; attempt++) {
            try (var connection = redis.getRequiredConnectionFactory().getConnection()) {
                connection.ping();
                return true;
            } catch (RuntimeException e) {
                if (attempt == RETRY_ATTEMPTS) log.warn("Warm-up: Redis not reachable ({})", e.toString());
                else pause();
            }
        }
        return false;
    }

    private static void pause() {
        try {
            Thread.sleep(RETRY_PAUSE_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
