package com.example.ratelimiter.config;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.example.ratelimiter.adaptive.AdaptiveEngineProperties;
import com.example.ratelimiter.adaptive.AdaptiveIntegrationProperties;
import com.example.ratelimiter.adaptive.lock.AdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.lock.NoopAdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.lock.RedisAdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.store.AdaptiveLimitStore;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusOutboxStore;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusStore;
import com.example.ratelimiter.adaptive.store.InMemoryAdaptiveLimitStore;
import com.example.ratelimiter.adaptive.store.InMemoryAdaptiveStatusStore;
import com.example.ratelimiter.adaptive.store.NoopAdaptiveStatusOutboxStore;
import com.example.ratelimiter.adaptive.store.RedisAdaptiveLimitStore;
import com.example.ratelimiter.adaptive.store.RedisAdaptiveStatusOutboxStore;
import com.example.ratelimiter.adaptive.store.RedisAdaptiveStatusStore;
import com.example.ratelimiter.gateway.adaptive.GatewayAdaptiveLimitStore;
import com.example.ratelimiter.gateway.adaptive.InMemoryGatewayAdaptiveLimitStore;
import com.example.ratelimiter.gateway.adaptive.RedisGatewayAdaptiveLimitStore;
import com.example.ratelimiter.monitoring.CompletedWindowStore;
import com.example.ratelimiter.monitoring.InMemoryCompletedWindowStore;
import com.example.ratelimiter.monitoring.InMemoryMonitoringWindowSequenceAllocator;
import com.example.ratelimiter.monitoring.MonitoringWindowSequenceAllocator;
import com.example.ratelimiter.monitoring.RedisCompletedWindowStore;
import com.example.ratelimiter.monitoring.RedisMonitoringWindowSequenceAllocator;
import com.example.ratelimiter.ratelimit.store.CounterStore;
import com.example.ratelimiter.ratelimit.store.InMemoryCounterStore;
import com.example.ratelimiter.ratelimit.store.InMemoryTargetQuotaStore;
import com.example.ratelimiter.ratelimit.store.RedisCounterStore;
import com.example.ratelimiter.ratelimit.store.RedisTargetQuotaStore;
import com.example.ratelimiter.ratelimit.store.TargetQuotaStore;
import com.fasterxml.jackson.databind.ObjectMapper;

@Configuration
public class RateLimitStoreConfiguration {

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public CounterStore inMemoryCounterStore(RateLimitProperties properties) {
        return new InMemoryCounterStore(properties.getMaxTrackedClients());
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public CounterStore redisCounterStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties) {
        return new RedisCounterStore(redisTemplate, properties);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public TargetQuotaStore inMemoryTargetQuotaStore(Clock clock) {
        return new InMemoryTargetQuotaStore(clock);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public TargetQuotaStore redisTargetQuotaStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties) {
        return new RedisTargetQuotaStore(redisTemplate, properties);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public AdaptiveLimitStore inMemoryAdaptiveLimitStore(AdaptiveEngineProperties properties) {
        return new InMemoryAdaptiveLimitStore(
                properties.getInitialLimit(), properties.getMinLimit(), properties.getMaxLimit());
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public AdaptiveLimitStore redisAdaptiveLimitStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties redisProperties, AdaptiveEngineProperties engineProperties) {
        return new RedisAdaptiveLimitStore(redisTemplate, redisProperties, engineProperties);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public GatewayAdaptiveLimitStore inMemoryGatewayAdaptiveLimitStore() {
        return new InMemoryGatewayAdaptiveLimitStore();
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public GatewayAdaptiveLimitStore redisGatewayAdaptiveLimitStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties redisProperties) {
        return new RedisGatewayAdaptiveLimitStore(redisTemplate, redisProperties);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public AdaptiveEvaluationLock noopAdaptiveEvaluationLock() {
        return new NoopAdaptiveEvaluationLock();
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public AdaptiveEvaluationLock redisAdaptiveEvaluationLock(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties redisProperties,
            AdaptiveIntegrationProperties integrationProperties) {
        return new RedisAdaptiveEvaluationLock(redisTemplate, redisProperties, integrationProperties);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public MonitoringWindowSequenceAllocator inMemoryMonitoringWindowSequenceAllocator() {
        return new InMemoryMonitoringWindowSequenceAllocator();
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public MonitoringWindowSequenceAllocator redisMonitoringWindowSequenceAllocator(
            StringRedisTemplate redisTemplate, RedisRateLimitProperties properties) {
        return new RedisMonitoringWindowSequenceAllocator(redisTemplate, properties);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public CompletedWindowStore inMemoryCompletedWindowStore() {
        return new InMemoryCompletedWindowStore();
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public CompletedWindowStore redisCompletedWindowStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties, ObjectMapper objectMapper,
            MonitoringWindowSequenceAllocator sequenceAllocator) {
        return new RedisCompletedWindowStore(redisTemplate, properties, objectMapper, sequenceAllocator);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public AdaptiveStatusStore inMemoryAdaptiveStatusStore() {
        return new InMemoryAdaptiveStatusStore();
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public AdaptiveStatusStore redisAdaptiveStatusStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties, ObjectMapper objectMapper) {
        return new RedisAdaptiveStatusStore(redisTemplate, properties, objectMapper);
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "memory", matchIfMissing = true)
    public AdaptiveStatusOutboxStore noopAdaptiveStatusOutboxStore() {
        return new NoopAdaptiveStatusOutboxStore();
    }

    @Bean
    @ConditionalOnProperty(name = "rate-limit.store", havingValue = "redis")
    public AdaptiveStatusOutboxStore redisAdaptiveStatusOutboxStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties, ObjectMapper objectMapper) {
        return new RedisAdaptiveStatusOutboxStore(redisTemplate, properties, objectMapper);
    }
}
