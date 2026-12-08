package com.payguard.fraud;

import com.payguard.fraud.adapter.out.kafka.KafkaDecisionPublisher;
import com.payguard.fraud.adapter.out.redis.RedisVelocityStore;
import com.payguard.fraud.application.ScorePaymentService;
import com.payguard.fraud.application.ScorePaymentService.DecisionPublisher;
import com.payguard.fraud.domain.RiskEngine;
import com.payguard.fraud.domain.RiskModel;
import com.payguard.fraud.domain.Rules;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;

@SpringBootApplication
public class FraudServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(FraudServiceApplication.class, args);
    }

    @Bean
    RiskEngine riskEngine() {
        return new RiskEngine(Rules.standard(), new RiskModel.Logistic());
    }

    @Bean
    RedisVelocityStore velocityStore(StringRedisTemplate redis, MeterRegistry meters,
            @Value("${payguard.fraud.velocity-deadline:40ms}") Duration deadline) {
        return new RedisVelocityStore(redis, deadline, meters);
    }

    @Bean
    @ConditionalOnProperty(name = "payguard.fraud.publish-decisions", havingValue = "true", matchIfMissing = true)
    DecisionPublisher kafkaDecisionPublisher(KafkaTemplate<String, Object> kafka, Clock clock, MeterRegistry meters) {
        return new KafkaDecisionPublisher(kafka, clock, meters);
    }

    @Bean
    @ConditionalOnProperty(name = "payguard.fraud.publish-decisions", havingValue = "false")
    DecisionPublisher noopDecisionPublisher() {
        return (input, features, assessment, latency) -> { };
    }

    @Bean
    ScorePaymentService scorePaymentService(RedisVelocityStore velocity, RiskEngine engine, DecisionPublisher publisher) {
        return new ScorePaymentService(velocity, engine, publisher);
    }

    @Bean
    @ConditionalOnProperty(name = "payguard.warmup.enabled", havingValue = "true", matchIfMissing = true)
    Warmup warmup(StringRedisTemplate redis, RedisVelocityStore velocity, RiskEngine engine, ObjectMapper json, ObjectProvider<KafkaTemplate<String, Object>> kafka,
            org.springframework.core.env.Environment env) {
        return new Warmup(redis, velocity, engine, json, kafka, env);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
