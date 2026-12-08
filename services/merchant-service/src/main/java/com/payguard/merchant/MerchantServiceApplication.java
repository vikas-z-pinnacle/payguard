package com.payguard.merchant;

import com.payguard.common.db.TenantSession;
import com.payguard.common.kafka.AvroPayloads;
import com.payguard.common.kafka.OutboxWriter;
import com.payguard.merchant.adapter.out.crypto.KmsKeyring;
import com.payguard.merchant.adapter.out.crypto.LocalKeyring;
import com.payguard.merchant.adapter.out.persistence.JdbcMerchantStore;
import com.payguard.merchant.adapter.out.persistence.OutboxMerchantEvents;
import com.payguard.merchant.application.CredentialService;
import com.payguard.merchant.application.MerchantPorts.Keyring;
import com.payguard.merchant.application.MerchantService;
import java.time.Clock;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.kms.KmsClient;

/** merchant-service produces events only through the outbox (Debezium), so it needs no Kafka client. */
@SpringBootApplication(exclude = KafkaAutoConfiguration.class)
@EnableConfigurationProperties(MerchantServiceApplication.KeyringProperties.class)
public class MerchantServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(MerchantServiceApplication.class, args);
    }

    /**
     * @param provider {@code local} (KEKs from the secrets manager; local dev) or {@code aws-kms} (production)
     * @param kmsKeyId KMS key ARN/alias; local KEKs, if configured, remain readable during a migration
     */
    @ConfigurationProperties("payguard.merchant.keyring")
    public record KeyringProperties(String provider, String kmsKeyId, String activeKekId, Map<String, String> keks) {}

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
        return new TransactionTemplate(txManager);
    }

    @Bean
    JdbcMerchantStore merchantStore(JdbcClient jdbc) {
        return new JdbcMerchantStore(jdbc, new TenantSession(jdbc));
    }

    @Bean(destroyMethod = "")
    Keyring keyring(KeyringProperties p) {
        boolean hasLocal = p.keks() != null && p.keks().values().stream().anyMatch(v -> v != null && !v.isBlank());
        Keyring local = hasLocal ? new LocalKeyring(p.activeKekId(), p.keks()) : null;
        if ("aws-kms".equals(p.provider())) {
            return new KmsKeyring(KmsClient.builder().httpClient(UrlConnectionHttpClient.create()).build(), p.kmsKeyId(), local);
        }
        if (local == null) throw new IllegalStateException("payguard.merchant.keyring: no local KEK configured and provider is not aws-kms");
        return local;
    }

    @Bean
    OutboxWriter outboxWriter(JdbcClient jdbc, Clock clock,
            @Value("${payguard.schema-registry.url}") String registryUrl,
            @Value("${payguard.schema-registry.auto-register:false}") boolean autoRegister) {
        return new OutboxWriter(jdbc, new AvroPayloads(registryUrl, autoRegister), OutboxMerchantEvents.TOPICS, clock);
    }

    @Bean
    OutboxMerchantEvents merchantEvents(OutboxWriter outbox, Clock clock) {
        return new OutboxMerchantEvents(outbox, clock);
    }

    /** Not ready until every outbox schema id is cached (ADR-0029); in the readiness group via application.yml. */
    @Bean
    com.payguard.common.kafka.OutboxSchemaReadiness outboxSchemas(OutboxWriter outbox) {
        return new com.payguard.common.kafka.OutboxSchemaReadiness(outbox, java.time.Duration.ofSeconds(5));
    }

    @Bean
    MerchantService merchantService(JdbcMerchantStore store, OutboxMerchantEvents events, TransactionTemplate tx, Clock clock) {
        return new MerchantService(store, events, tx, clock);
    }

    @Bean
    CredentialService credentialService(JdbcMerchantStore store, OutboxMerchantEvents events, Keyring keyring, TransactionTemplate tx, Clock clock) {
        return new CredentialService(store, events, keyring, tx, clock);
    }
}
