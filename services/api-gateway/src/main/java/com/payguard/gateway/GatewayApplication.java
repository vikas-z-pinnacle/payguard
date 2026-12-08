package com.payguard.gateway;

import com.payguard.gateway.api.CredentialStore;
import com.payguard.gateway.api.RedisGuards;
import com.payguard.gateway.api.RevocationConsumer;
import com.payguard.gateway.bff.DashboardIdentity;
import com.payguard.gateway.edge.InternalTokenMinter;
import com.payguard.gateway.edge.LoadShedder;
import com.payguard.gateway.edge.UpstreamProxy;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

@SpringBootApplication(exclude = KafkaAutoConfiguration.class)
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    CredentialStore credentialStore(GatewayProperties p) {
        // ADR-0016: 200 ms timeout, 2 jittered retries; contract: cache at most 5 minutes.
        return new CredentialStore(p.merchantServiceUrl(), Duration.ofMillis(200), Duration.ofMinutes(5));
    }

    @Bean
    RedisGuards redisGuards(StringRedisTemplate redis, GatewayProperties p) {
        return new RedisGuards(redis, p.podCount());
    }

    @Bean
    LoadShedder loadShedder(GatewayProperties p) {
        return new LoadShedder(p.maxInFlightPerUpstream());
    }

    @Bean
    InternalTokenMinter internalTokenMinter(GatewayProperties p, Clock clock) {
        return new InternalTokenMinter(p.signingKeyPem(), p.issuer(), p.tokenTtl(), clock);
    }

    @Bean
    UpstreamProxy upstreamProxy() {
        return new UpstreamProxy();
    }

    @Bean
    DashboardIdentity dashboardIdentity(GatewayProperties p, Clock clock, @Value("${payguard.gateway.livemode:true}") boolean livemode) {
        return new DashboardIdentity(p.merchantServiceUrl(), p.rolesClaim(), p.sessionAbsoluteTimeout(), clock, livemode);
    }

    @Bean
    @ConditionalOnProperty(name = "payguard.gateway.revocation-consumer-enabled", havingValue = "true", matchIfMissing = true)
    RevocationConsumer revocationConsumer(GatewayProperties p, CredentialStore credentials) {
        return new RevocationConsumer(p.kafkaBootstrapServers(), p.schemaRegistryUrl(), p.revocationTopic(), credentials);
    }
}
