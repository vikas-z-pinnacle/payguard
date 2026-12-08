package com.payguard.ledger;

import com.payguard.common.db.TenantSession;
import com.payguard.common.kafka.AvroPayloads;
import com.payguard.common.kafka.OutboxWriter;
import com.payguard.ledger.adapter.in.kafka.LedgerKafkaListeners;
import com.payguard.ledger.adapter.out.persistence.JdbcLedgerStore;
import com.payguard.ledger.adapter.out.persistence.OutboxLedgerEvents;
import com.payguard.ledger.application.PostingService;
import com.payguard.ledger.application.ReservationService;
import com.payguard.ledger.application.SettlementService;
import com.payguard.ledger.domain.PostingRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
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
public class LedgerServiceApplication {

    private static final Logger log = LoggerFactory.getLogger(LedgerServiceApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(LedgerServiceApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
        return new TransactionTemplate(txManager);
    }

    @Bean
    TenantSession tenantSession(JdbcClient jdbc) {
        return new TenantSession(jdbc);
    }

    @Bean
    JdbcLedgerStore ledgerStore(JdbcClient jdbc, TenantSession tenant, Clock clock, PlatformTransactionManager txManager) {
        return new JdbcLedgerStore(jdbc, tenant, clock, txManager);
    }

    @Bean
    OutboxWriter outboxWriter(JdbcClient jdbc, Clock clock,
            @Value("${payguard.schema-registry.url}") String registryUrl,
            @Value("${payguard.schema-registry.auto-register:false}") boolean autoRegister) {
        return new OutboxWriter(jdbc, new AvroPayloads(registryUrl, autoRegister),
                Map.of(OutboxLedgerEvents.AGGREGATE_TYPE, OutboxLedgerEvents.TOPIC), clock);
    }

    @Bean
    OutboxLedgerEvents ledgerEvents(OutboxWriter outbox, Clock clock) {
        return new OutboxLedgerEvents(outbox, clock);
    }

    /** Not ready until every outbox schema id is cached (ADR-0029); in the readiness group via application.yml. */
    @Bean
    com.payguard.common.kafka.OutboxSchemaReadiness outboxSchemas(OutboxWriter outbox) {
        return new com.payguard.common.kafka.OutboxSchemaReadiness(outbox, java.time.Duration.ofSeconds(5));
    }

    @Bean
    PostingRules postingRules(@Value("${payguard.ledger.fee-basis-points:200}") long feeBps) {
        return new PostingRules(PostingRules.FeePolicy.basisPoints(feeBps));
    }

    @Bean
    PostingService postingService(JdbcLedgerStore store, OutboxLedgerEvents events, PostingRules rules, TransactionTemplate tx) {
        return new PostingService(store, events, rules, tx);
    }

    @Bean
    ReservationService reservationService(JdbcLedgerStore store, OutboxLedgerEvents events, PostingRules rules,
            TransactionTemplate tx, Clock clock) {
        return new ReservationService(store, events, rules, tx, clock);
    }

    @Bean
    SettlementService settlementService(JdbcLedgerStore store, OutboxLedgerEvents events, PostingRules rules,
            TransactionTemplate tx, Clock clock) {
        return new SettlementService(store, events, rules, tx, clock);
    }

    @Bean
    LedgerKafkaListeners ledgerKafkaListeners(PostingService postings, JdbcLedgerStore store, TransactionTemplate tx) {
        return new LedgerKafkaListeners(postings, store, tx);
    }

    /**
     * Batch consumers: blocking retries with back-off (the whole batch is one DB transaction),
     * then the failing records go to <topic>.dlt. Deserialisation failures skip the retries.
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> template) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, error) -> new TopicPartition(record.topic() + ".dlt", -1));
        ExponentialBackOff backOff = new ExponentialBackOff(1_000, 4.0);
        backOff.setMaxElapsedTime(Duration.ofSeconds(30).toMillis());
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(org.springframework.kafka.support.serializer.DeserializationException.class);
        return handler;
    }

    /**
     * Daily settlement (T+N). No leader election needed: settlement ids are derived from the
     * cutoff, so concurrent or repeated runs post each settlement exactly once.
     */
    @Bean
    SettlementJob settlementJob(SettlementService settlement, Clock clock,
            @Value("${payguard.ledger.settlement-delay:P1D}") Duration delay) {
        return new SettlementJob(settlement, clock, delay);
    }

    static class SettlementJob {
        private final SettlementService settlement;
        private final Clock clock;
        private final Duration delay;

        SettlementJob(SettlementService settlement, Clock clock, Duration delay) {
            this.settlement = settlement;
            this.clock = clock;
            this.delay = delay;
        }

        @Scheduled(cron = "${payguard.ledger.settlement-cron:0 30 0 * * *}", zone = "UTC")
        void run() {
            Instant cutoff = clock.instant().truncatedTo(ChronoUnit.DAYS).minus(delay);
            int settled = settlement.settle(cutoff);
            log.info("Settlement up to {}: {} merchant account(s) settled", cutoff, settled);
        }
    }
}
