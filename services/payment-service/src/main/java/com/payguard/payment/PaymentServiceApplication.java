package com.payguard.payment;

import com.payguard.common.db.TenantSession;
import com.payguard.common.kafka.AvroPayloads;
import com.payguard.common.kafka.OutboxSchemaReadiness;
import com.payguard.common.kafka.OutboxWriter;
import com.payguard.common.web.WebCommonAutoConfiguration;
import com.payguard.payment.adapter.in.kafka.PaymentKafkaListeners;
import com.payguard.payment.adapter.in.web.RequestSecurity;
import com.payguard.payment.adapter.out.acquirer.SimulatedAcquirer;
import com.payguard.payment.adapter.out.http.FraudClient;
import com.payguard.payment.adapter.out.http.LedgerClient;
import com.payguard.payment.adapter.out.merchant.MerchantBankAccounts;
import com.payguard.payment.adapter.out.persistence.JdbcPaymentStore;
import com.payguard.payment.adapter.out.persistence.OutboxPaymentEvents;
import com.payguard.payment.adapter.out.redis.RedisIdempotencyCache;
import com.payguard.payment.adapter.out.vault.JwsCardMetadataVerifier;
import com.payguard.payment.application.CreatePaymentService;
import com.payguard.payment.application.PaymentOperations;
import com.payguard.payment.application.ReviewService;
import com.payguard.payment.application.PayoutService;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.ExponentialBackOff;

@SpringBootApplication
@EnableScheduling
public class PaymentServiceApplication {

    private static final Logger log = LoggerFactory.getLogger(PaymentServiceApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(PaymentServiceApplication.class, args);
    }

    @Bean Clock clock() { return Clock.systemUTC(); }

    @Bean TransactionTemplate transactionTemplate(PlatformTransactionManager tm) { return new TransactionTemplate(tm); }

    @Bean TenantSession tenantSession(JdbcClient jdbc) { return new TenantSession(jdbc); }

    @Bean JdbcPaymentStore paymentStore(JdbcClient jdbc, TenantSession tenant, Clock clock) {
        return new JdbcPaymentStore(jdbc, tenant, clock);
    }

    @Bean OutboxWriter outboxWriter(JdbcClient jdbc, Clock clock, @Value("${payguard.schema-registry.url}") String registry,
            @Value("${payguard.schema-registry.auto-register:false}") boolean autoRegister) {
        return new OutboxWriter(jdbc, new AvroPayloads(registry, autoRegister), Map.of(
                OutboxPaymentEvents.PAYMENT, "payments.payment.events.v1",
                OutboxPaymentEvents.PAYOUT, "payments.payout.events.v1"), clock);
    }

    @Bean OutboxPaymentEvents paymentEvents(OutboxWriter writer, Clock clock) { return new OutboxPaymentEvents(writer, clock); }

    /** Not ready until every outbox schema id is cached (ADR-0029); in the readiness group via application.yml. */
    @Bean OutboxSchemaReadiness outboxSchemas(OutboxWriter writer) { return new OutboxSchemaReadiness(writer, Duration.ofSeconds(5)); }

    @Bean RedisIdempotencyCache idempotencyCache(StringRedisTemplate redis) { return new RedisIdempotencyCache(redis); }

    @Bean FraudClient fraudClient(@Value("${payguard.payment.fraud.base-url}") String url,
            @Value("${payguard.payment.fraud.timeout:150ms}") Duration timeout, io.micrometer.core.instrument.MeterRegistry meters) {
        return new FraudClient(url, timeout, meters);
    }

    @Bean LedgerClient ledgerClient(@Value("${payguard.payment.ledger.base-url}") String url,
            @Value("${payguard.payment.ledger.timeout:500ms}") Duration timeout) {
        return new LedgerClient(url, timeout);
    }

    @Bean SimulatedAcquirer acquirer(@Value("${payguard.payment.acquirer.simulated-latency:20ms}") Duration latency) {
        return new SimulatedAcquirer(latency);
    }

    @Bean JwsCardMetadataVerifier cardMetadataVerifier(@Value("${payguard.payment.vault.public-key-pem}") String pem, Clock clock) {
        return new JwsCardMetadataVerifier(WebCommonAutoConfiguration.parseEcPublicKey(pem), clock);
    }

    @Bean MerchantBankAccounts bankAccounts(@Value("${payguard.payment.merchant.base-url}") String baseUrl,
            @Value("${payguard.payment.merchant.timeout:200ms}") Duration timeout) {
        return new MerchantBankAccounts(baseUrl, timeout);
    }

    @Bean RequestSecurity requestSecurity(@Value("${payguard.payment.pii-hash-key}") String key) { return new RequestSecurity(key); }

    @Bean CreatePaymentService createPaymentService(JdbcPaymentStore store, RedisIdempotencyCache cache, JwsCardMetadataVerifier cards,
            FraudClient fraud, SimulatedAcquirer acquirer, OutboxPaymentEvents outbox, TransactionTemplate tx, Clock clock) {
        return new CreatePaymentService(store, cache, cards, fraud, acquirer, outbox, tx, clock);
    }

    @Bean PaymentOperations paymentOperations(JdbcPaymentStore store, SimulatedAcquirer acquirer, OutboxPaymentEvents outbox,
            CreatePaymentService creation, TransactionTemplate tx, Clock clock) {
        return new PaymentOperations(store, acquirer, outbox, creation, tx, clock);
    }

    @Bean PayoutService payoutService(JdbcPaymentStore store, LedgerClient ledger, MerchantBankAccounts banks,
            OutboxPaymentEvents outbox, TransactionTemplate tx, Clock clock) {
        return new PayoutService(store, ledger, banks, outbox, tx, clock);
    }

    @Bean PaymentKafkaListeners paymentKafkaListeners(PaymentOperations operations) { return new PaymentKafkaListeners(operations); }

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> template) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, error) -> new org.apache.kafka.common.TopicPartition(record.topic() + ".dlt", -1));
        ExponentialBackOff backOff = new ExponentialBackOff(1_000, 4.0);
        backOff.setMaxElapsedTime(Duration.ofSeconds(60).toMillis());
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(org.springframework.kafka.support.serializer.DeserializationException.class);
        return handler;
    }

    /** Resolves AUTHORIZING payments left by crashes or acquirer timeouts (ADR-0003). Safe on every pod: optimistic locking. */
    @Bean
    @ConditionalOnProperty(name = "payguard.payment.recovery.enabled", havingValue = "true", matchIfMissing = true)
    RecoveryJob recoveryJob(PaymentOperations operations, ReviewService reviews) {
        return new RecoveryJob(operations, reviews);
    }

    @Bean ReviewService reviewService(JdbcPaymentStore store, SimulatedAcquirer acquirer, OutboxPaymentEvents outbox, TransactionTemplate tx,
            Clock clock, @Value("${payguard.payment.review.auto-reject-after:24h}") Duration autoRejectAfter) {
        return new ReviewService(store, acquirer, outbox, tx, clock, autoRejectAfter);
    }

    /**
     * Warms the Redis connection and the whole fraud-scoring call path before the pod reports ready (readiness is
     * published after ApplicationRunners), so a fresh pod's first payments don't fall back on cold paths
     * (ADR-0028 §8). Best effort: if fraud-service isn't up yet, startup continues.
     */
    @Bean
    @ConditionalOnProperty(name = "payguard.warmup.enabled", havingValue = "true", matchIfMissing = true)
    org.springframework.boot.ApplicationRunner warmup(StringRedisTemplate redis, FraudClient fraud) {
        return args -> {
            long started = System.nanoTime();
            // The first command also opens the connection and can exceed the 50 ms command timeout: retry briefly.
            for (int attempt = 1; attempt <= 10; attempt++) {
                try (var connection = redis.getRequiredConnectionFactory().getConnection()) {
                    connection.ping();
                    break;
                } catch (RuntimeException e) {
                    if (attempt == 10) log.warn("Warm-up: Redis not reachable ({})", e.toString());
                    else Thread.sleep(250);
                }
            }
            // Real scoring calls in fraud-service's warm-up mode (no velocity write, no event), several at a time,
            // because the first concurrent batch was what missed the 150 ms budget on a fresh pod.
            // Early calls may time out (150 ms) while fraud-service is still cold; that is what warm-up pushes through.
            // Give up only after many failures (fraud-service not running), so startup is never held for long.
            var failures = new java.util.concurrent.atomic.AtomicInteger();
            var lastError = new java.util.concurrent.atomic.AtomicReference<RuntimeException>();
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8, Thread.ofVirtual().factory())) {
                for (int i = 0; i < 200; i++) {
                    pool.execute(() -> {
                        if (failures.get() >= 40) return;
                        try {
                            fraud.warmUp();
                        } catch (RuntimeException e) {
                            failures.incrementAndGet();
                            lastError.set(e);
                        }
                    });
                }
            }
            if (failures.get() >= 40) log.warn("Warm-up: fraud-service not reachable ({})", lastError.get().toString());
            log.info("Warm-up done in {} ms ({} of the fraud warm-up calls failed)", (System.nanoTime() - started) / 1_000_000,
                    failures.get());
        };
    }

    static class RecoveryJob {
        private final PaymentOperations operations;
        private final ReviewService reviews;

        RecoveryJob(PaymentOperations operations, ReviewService reviews) {
            this.operations = operations;
            this.reviews = reviews;
        }

        @Scheduled(fixedDelayString = "${payguard.payment.recovery.interval:10s}")
        void run() {
            int resolved = operations.recoverStaleAuthorizations(Duration.ofSeconds(30), 200);
            if (resolved > 0) log.info("Recovered {} payment(s) stuck in AUTHORIZING", resolved);
            int expired = reviews.autoRejectExpired(200);
            if (expired > 0) log.info("Auto-rejected {} review(s) older than 24 h", expired);
        }
    }
}
