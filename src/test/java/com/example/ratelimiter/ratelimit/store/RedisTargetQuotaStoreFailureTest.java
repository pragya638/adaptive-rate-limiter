package com.example.ratelimiter.ratelimit.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import com.example.ratelimiter.api.TargetLimitAlgorithm;
import com.example.ratelimiter.api.TargetLimitConfig;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.ratelimit.RateLimitDecision;

class RedisTargetQuotaStoreFailureTest {

    private static final TargetLimitConfig CONFIG = new TargetLimitConfig(
            TargetLimitAlgorithm.FIXED_WINDOW, 2, 60, 2);

    @Test
    void openFailureModeAllowsButMarksTheDecisionDegraded() {
        RedisRateLimitProperties properties = new RedisRateLimitProperties();
        properties.setFailureMode(RedisRateLimitProperties.FailureMode.OPEN);
        RedisTargetQuotaStore store = new RedisTargetQuotaStore(new FailingRedisTemplate(), properties);

        RateLimitDecision decision = store.tryAcquire(1L, "client", CONFIG, 2);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.remaining()).isEqualTo(2);
        assertThat(decision.degraded()).isTrue();
        assertThat(decision.failClosed()).isFalse();
    }

    @Test
    void closedFailureModeRejectsWithoutUsingALocalFallback() {
        RedisRateLimitProperties properties = new RedisRateLimitProperties();
        properties.setFailureMode(RedisRateLimitProperties.FailureMode.CLOSED);
        RedisTargetQuotaStore store = new RedisTargetQuotaStore(new FailingRedisTemplate(), properties);

        RateLimitDecision first = store.tryAcquire(1L, "client", CONFIG, 2);
        RateLimitDecision second = store.tryAcquire(1L, "client", CONFIG, 2);

        assertThat(first.allowed()).isFalse();
        assertThat(first.degraded()).isTrue();
        assertThat(first.failClosed()).isTrue();
        assertThat(first.retryAfterSeconds()).isPositive();
        assertThat(second.allowed()).isFalse();
    }

    private static final class FailingRedisTemplate extends StringRedisTemplate {

        @Override
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            throw new IllegalStateException("redis unavailable");
        }
    }
}
