package com.payguard.analytics.ingest;

import com.clickhouse.client.api.Client;
import com.payguard.analytics.core.ClickHouseConfig;
import com.payguard.analytics.core.GenericAvro;
import com.payguard.analytics.ingest.adapter.in.IngestRunner;
import com.payguard.analytics.ingest.adapter.out.ClickHouseRowSink;
import com.payguard.analytics.ingest.adapter.out.KafkaDeadLetters;
import com.payguard.analytics.ingest.adapter.out.MicrometerIngestMetrics;
import com.payguard.analytics.ingest.application.IngestLoop;
import com.payguard.analytics.ingest.application.IngestPorts.IngestMetrics;
import com.payguard.analytics.ingest.domain.IngestTopic;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@SpringBootApplication(exclude = KafkaAutoConfiguration.class)
@EnableConfigurationProperties({IngestorApplication.IngestProperties.class, IngestorApplication.ClickHouseProperties.class})
public class IngestorApplication {

    public static void main(String[] args) {
        SpringApplication.run(IngestorApplication.class, args);
    }

    /**
     * @param consumersPerTopic threads (one KafkaConsumer each) per topic in this pod
     * @param maxBlockRows      block size cap per partition
     * @param maxBlockWait      oldest record age that forces a block (freshness budget, N9 = 10 s)
     */
    @ConfigurationProperties("payguard.ingest")
    public record IngestProperties(String bootstrapServers, String schemaRegistryUrl, String groupId, List<String> topics,
                                   int consumersPerTopic, int maxBlockRows, Duration maxBlockWait, Duration maxBackoff,
                                   Map<String, String> kafka) {
        public IngestProperties {
            if (groupId == null) groupId = "analytics-ingestor";
            if (topics == null || topics.isEmpty()) topics = List.of(IngestTopic.values()).stream().map(IngestTopic::topic).toList();
            if (consumersPerTopic <= 0) consumersPerTopic = 1;
            if (maxBlockRows <= 0) maxBlockRows = 20_000;
            if (maxBlockWait == null) maxBlockWait = Duration.ofSeconds(2);
            if (maxBackoff == null) maxBackoff = Duration.ofSeconds(30);
            if (kafka == null) kafka = Map.of();
        }
    }

    @ConfigurationProperties("payguard.clickhouse")
    public record ClickHouseProperties(String url, String username, String password, String database, Duration socketTimeout) {}

    @Bean(destroyMethod = "close")
    Client clickHouse(ClickHouseProperties p) {
        return new ClickHouseConfig(p.url(), p.username(), p.password(), p.database(), p.socketTimeout(), 20).newClient("analytics-ingestor");
    }

    @Bean(destroyMethod = "close")
    Producer<byte[], byte[]> deadLetterProducer(IngestProperties p) {
        Map<String, Object> config = new HashMap<>(p.kafka());
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, p.bootstrapServers());
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.CLIENT_ID_CONFIG, "analytics-ingestor-dlt");
        return new KafkaProducer<>(config, new ByteArraySerializer(), new ByteArraySerializer());
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    IngestMetrics ingestMetrics(MeterRegistry registry, Clock clock) {
        return new MicrometerIngestMetrics(registry, clock);
    }

    @Bean
    IngestRunner ingestRunner(IngestProperties p, ClickHouseProperties ch, Client clickHouse, Producer<byte[], byte[]> dltProducer,
                              IngestMetrics metrics) {
        ClickHouseRowSink sink = new ClickHouseRowSink(clickHouse, ch.socketTimeout() == null ? Duration.ofSeconds(30) : ch.socketTimeout());
        KafkaDeadLetters deadLetters = new KafkaDeadLetters(dltProducer, Duration.ofSeconds(10));
        IngestLoop.Settings settings = new IngestLoop.Settings(p.maxBlockRows(), p.maxBlockWait(), Duration.ofMillis(200), p.maxBackoff());
        List<Supplier<IngestLoop>> factories = new ArrayList<>();
        for (String topicName : p.topics()) {
            IngestTopic topic = IngestTopic.of(topicName);
            for (int i = 0; i < p.consumersPerTopic(); i++) {
                factories.add(() -> new IngestLoop(consumer(p), topicName, topic, new GenericAvro(p.schemaRegistryUrl())::decode,
                        sink, deadLetters, metrics, settings, System::nanoTime));
            }
        }
        return new IngestRunner(factories, System::nanoTime);
    }

    static KafkaConsumer<byte[], byte[]> consumer(IngestProperties p) {
        Map<String, Object> config = new HashMap<>(p.kafka());
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, p.bootstrapServers());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, p.groupId());
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        config.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, CooperativeStickyAssignor.class.getName());
        config.putIfAbsent(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 5_000);
        config.putIfAbsent(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, 200);
        return new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer());
    }
}
