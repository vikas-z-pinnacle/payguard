package com.payguard.analytics.api;

import com.clickhouse.client.api.Client;
import com.payguard.analytics.api.adapter.in.kafka.LiveFeedConsumer;
import com.payguard.analytics.api.adapter.in.web.LiveController.LiveSettings;
import com.payguard.analytics.api.adapter.out.LogAuditLog;
import com.payguard.analytics.api.adapter.out.RedisStreamLimiter;
import com.payguard.analytics.api.adapter.out.clickhouse.ClickHouseAnalyticsStore;
import com.payguard.analytics.api.application.AnalyticsPorts.AnalyticsStore;
import com.payguard.analytics.api.application.AnalyticsPorts.AuditLog;
import com.payguard.analytics.api.application.AnalyticsPorts.StreamLimiter;
import com.payguard.analytics.api.application.AnalyticsService;
import com.payguard.analytics.api.application.LiveHub;
import com.payguard.analytics.core.ClickHouseConfig;
import com.payguard.analytics.core.GenericAvro;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

@SpringBootApplication(exclude = KafkaAutoConfiguration.class)
@EnableConfigurationProperties({AnalyticsApiApplication.AnalyticsProperties.class, AnalyticsApiApplication.ClickHouseProperties.class,
        AnalyticsApiApplication.LiveProperties.class})
public class AnalyticsApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(AnalyticsApiApplication.class, args);
    }

    /**
     * @param maxConcurrentQueries per pod; capacity §6: 200 queries/s over 4 pods at ~100 ms each ≈ 5 in flight per pod
     */
    @ConfigurationProperties("payguard.analytics")
    public record AnalyticsProperties(String defaultCurrency, Duration recentCacheTtl, Duration historicalCacheTtl, long cacheMaxEntries,
                                      int maxConcurrentQueries, Duration queueTimeout, int maxExecutionSeconds) {
        public AnalyticsProperties {
            if (defaultCurrency == null) defaultCurrency = "INR";
            if (recentCacheTtl == null) recentCacheTtl = Duration.ofSeconds(10);
            if (historicalCacheTtl == null) historicalCacheTtl = Duration.ofMinutes(5);
            if (cacheMaxEntries <= 0) cacheMaxEntries = 10_000;
            if (maxConcurrentQueries <= 0) maxConcurrentQueries = 32;
            if (queueTimeout == null) queueTimeout = Duration.ofSeconds(2);
            if (maxExecutionSeconds <= 0) maxExecutionSeconds = 10;
        }
    }

    @ConfigurationProperties("payguard.clickhouse")
    public record ClickHouseProperties(String url, String database, String merchantUser, String merchantPassword,
                                       String opsUser, String opsPassword, Duration socketTimeout) {}

    @ConfigurationProperties("payguard.live")
    public record LiveProperties(String bootstrapServers, String schemaRegistryUrl, Duration tick, Duration keepalive,
                                 Duration streamTimeout, int maxStreamsPerUser, Map<String, String> kafka) {
        public LiveProperties {
            if (tick == null) tick = Duration.ofMillis(500);
            if (keepalive == null) keepalive = Duration.ofSeconds(15);
            if (streamTimeout == null) streamTimeout = Duration.ofMinutes(30);
            if (maxStreamsPerUser <= 0) maxStreamsPerUser = 3;
            if (kafka == null) kafka = Map.of();
        }
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean(destroyMethod = "close")
    Client merchantReader(ClickHouseProperties p) {
        return new ClickHouseConfig(p.url(), p.merchantUser(), p.merchantPassword(), p.database(), p.socketTimeout(), 50)
                .newClient("analytics-api-merchant");
    }

    @Bean(destroyMethod = "close")
    Client opsReader(ClickHouseProperties p) {
        return new ClickHouseConfig(p.url(), p.opsUser(), p.opsPassword(), p.database(), p.socketTimeout(), 20)
                .newClient("analytics-api-ops");
    }

    @Bean
    AnalyticsStore analyticsStore(Client merchantReader, Client opsReader, AnalyticsProperties p) {
        return new ClickHouseAnalyticsStore(merchantReader, opsReader, p.maxConcurrentQueries(), p.queueTimeout(), p.maxExecutionSeconds());
    }

    @Bean
    AuditLog auditLog() {
        return new LogAuditLog();
    }

    @Bean
    AnalyticsService analyticsService(AnalyticsStore store, AuditLog audit, Clock clock, AnalyticsProperties p) {
        return new AnalyticsService(store, audit, clock, p.defaultCurrency(), p.recentCacheTtl(), p.historicalCacheTtl(), p.cacheMaxEntries());
    }

    @Bean
    LiveHub liveHub(Clock clock, AnalyticsProperties p) {
        return new LiveHub(clock, p.defaultCurrency());
    }

    @Bean
    StreamLimiter streamLimiter(StringRedisTemplate redis, Clock clock, LiveProperties live) {
        // A stream whose pod died stops heart-beating; after 3 missed keepalives it no longer counts.
        return new RedisStreamLimiter(redis, clock, live.maxStreamsPerUser(), live.keepalive().multipliedBy(3),
                live.streamTimeout().plusMinutes(5));
    }

    @Bean
    LiveSettings liveSettings(LiveProperties p) {
        return new LiveSettings(p.tick(), p.keepalive(), p.streamTimeout(), p.maxStreamsPerUser());
    }

    @Bean
    LiveFeedConsumer liveFeedConsumer(LiveProperties p, LiveHub hub) {
        return new LiveFeedConsumer(() -> {
            Map<String, Object> config = new HashMap<>(p.kafka());
            config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, p.bootstrapServers());
            // Unique group per pod instance: every pod receives every event (broadcast).
            config.put(ConsumerConfig.GROUP_ID_CONFIG, "analytics-api-live-" + UUID.randomUUID());
            config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
            config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
            config.putIfAbsent(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 2_000);
            return new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer());
        }, new GenericAvro(p.schemaRegistryUrl()), hub);
    }
}
