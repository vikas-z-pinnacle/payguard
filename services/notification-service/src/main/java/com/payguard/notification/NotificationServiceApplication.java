package com.payguard.notification;

import com.payguard.common.db.TenantSession;
import com.payguard.notification.adapter.in.kafka.NotificationKafkaListeners;
import com.payguard.notification.adapter.out.http.HttpWebhookSender;
import com.payguard.notification.adapter.out.http.MerchantSigningSecrets;
import com.payguard.notification.adapter.out.kafka.KafkaAttemptPublisher;
import com.payguard.notification.adapter.out.persistence.JdbcDeliveryStore;
import com.payguard.notification.application.DeliveryQueries;
import com.payguard.notification.application.Dispatcher;
import com.payguard.notification.application.FanOutService;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.ExponentialBackOff;

@SpringBootApplication
@EnableConfigurationProperties(NotificationServiceApplication.NotificationProperties.class)
public class NotificationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(NotificationServiceApplication.class, args);
    }

    /**
     * @param livemode             live or sandbox deployment (sandbox serves test keys only)
     * @param allowPrivateNetworks local development and tests only: disables the SSRF address check
     */
    @ConfigurationProperties("payguard.notification")
    public record NotificationProperties(boolean livemode, String merchantServiceUrl, Duration deliveryTimeout, int batchSize,
                                         int perEndpointConcurrency, int maxConnections, Duration lease, Duration idlePoll,
                                         boolean dispatcherEnabled, boolean allowPrivateNetworks) {
        public NotificationProperties {
            if (deliveryTimeout == null) deliveryTimeout = Duration.ofSeconds(5);
            if (batchSize <= 0) batchSize = 200;
            if (perEndpointConcurrency <= 0) perEndpointConcurrency = 10;
            if (maxConnections <= 0) maxConnections = 2_000;
            if (lease == null) lease = Duration.ofSeconds(60);
            if (idlePoll == null) idlePoll = Duration.ofMillis(250);
        }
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
    JdbcDeliveryStore deliveryStore(JdbcClient jdbc) {
        return new JdbcDeliveryStore(jdbc, new TenantSession(jdbc));
    }

    @Bean
    FanOutService fanOutService(JdbcDeliveryStore store, TransactionTemplate tx, Clock clock, NotificationProperties p) {
        return new FanOutService(store, tx, clock, p.livemode());
    }

    @Bean
    DeliveryQueries deliveryQueries(JdbcDeliveryStore store, TransactionTemplate tx, Clock clock) {
        return new DeliveryQueries(store, tx, clock);
    }

    @Bean(destroyMethod = "close")
    HttpWebhookSender webhookSender(NotificationProperties p) {
        return new HttpWebhookSender(p.deliveryTimeout(), p.maxConnections(), p.perEndpointConcurrency(), p.allowPrivateNetworks());
    }

    @Bean
    MerchantSigningSecrets signingSecrets(NotificationProperties p, Clock clock) {
        return new MerchantSigningSecrets(p.merchantServiceUrl(), Duration.ofMillis(200), Duration.ofMinutes(5), clock);
    }

    @Bean
    KafkaAttemptPublisher attemptPublisher(KafkaTemplate<String, Object> kafka, Clock clock) {
        return new KafkaAttemptPublisher(kafka, clock);
    }

    @Bean(destroyMethod = "shutdown")
    ExecutorService deliveryExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Bean
    Dispatcher dispatcher(JdbcDeliveryStore store, HttpWebhookSender sender, MerchantSigningSecrets secrets, KafkaAttemptPublisher publisher,
                          TransactionTemplate tx, Clock clock, ExecutorService deliveryExecutor, NotificationProperties p) {
        return new Dispatcher(store, sender, secrets, publisher, tx, clock, deliveryExecutor, p.batchSize(), p.perEndpointConcurrency(), p.lease());
    }

    /** Backlog gauges for webhook-storm detection (alert WebhookBacklogGrowing). */
    @Bean
    BacklogMetrics backlogMetrics(JdbcDeliveryStore store, TransactionTemplate tx, Clock clock,
                                  io.micrometer.core.instrument.MeterRegistry meters) {
        return new BacklogMetrics(store, tx, clock, meters, Duration.ofSeconds(30));
    }

    @Bean
    NotificationKafkaListeners notificationKafkaListeners(FanOutService fanOut) {
        return new NotificationKafkaListeners(fanOut);
    }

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

    @Bean
    DispatchLoop dispatchLoop(Dispatcher dispatcher, NotificationProperties p) {
        return new DispatchLoop(dispatcher, p.batchSize(), p.idlePoll(), p.dispatcherEnabled());
    }

    /** Runs dispatch rounds back to back while there is work, polling at {@code idlePoll} when idle. */
    static class DispatchLoop implements SmartLifecycle {
        private static final Logger log = LoggerFactory.getLogger(DispatchLoop.class);
        private final Dispatcher dispatcher;
        private final int batchSize;
        private final Duration idlePoll;
        private final boolean enabled;
        private volatile boolean running;
        private Thread thread;

        DispatchLoop(Dispatcher dispatcher, int batchSize, Duration idlePoll, boolean enabled) {
            this.dispatcher = dispatcher;
            this.batchSize = batchSize;
            this.idlePoll = idlePoll;
            this.enabled = enabled;
        }

        @Override
        public synchronized void start() {
            if (!enabled) return;
            running = true;
            thread = Thread.ofPlatform().name("webhook-dispatch").start(() -> {
                while (running) {
                    try {
                        if (dispatcher.runOnce() < batchSize) Thread.sleep(idlePoll);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (RuntimeException e) {
                        log.error("Dispatch round failed; retrying", e);
                        try {
                            Thread.sleep(idlePoll.multipliedBy(4));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            });
        }

        @Override
        public synchronized void stop() {
            running = false;
            if (thread != null) {
                thread.interrupt();
                try {
                    thread.join(Duration.ofSeconds(10));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }
}
