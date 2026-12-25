package com.example.ratelimiter.adaptive.lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.example.ratelimiter.adaptive.AdaptiveIntegrationProperties;
import com.example.ratelimiter.config.RedisRateLimitProperties;

class RedisAdaptiveEvaluationLockTest {

    private static final String TOKEN = "7:abc";

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOperations;
    private RedisRateLimitProperties properties;
    private AdaptiveIntegrationProperties integrationProperties;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        properties = new RedisRateLimitProperties();
        properties.setKeyPrefix("test");

        integrationProperties = new AdaptiveIntegrationProperties();
        integrationProperties.setEvaluationLockTtlSeconds(5);
    }

    @AfterEach
    void clearFence() {
        FencingContext.clear();
    }

    @Test
    void acquiresAndExposesFencingToken() {
        when(redisTemplate.execute(any(), eq(List.of("test:adaptive:lock", "test:adaptive:epoch")),
                anyString(), anyString())).thenReturn(TOKEN);
        RedisAdaptiveEvaluationLock lock = newLock();

        assertThat(lock.tryAcquire()).isTrue();
        assertThat(lock.fence()).isEqualTo(7L);
        assertThat(FencingContext.currentFence()).isEqualTo(7L);
    }

    @Test
    void doesNotAcquireWhenAnotherInstanceHoldsTheLock() {
        when(redisTemplate.execute(any(), anyList(), anyString(), anyString())).thenReturn(null);
        RedisAdaptiveEvaluationLock lock = newLock();

        assertThat(lock.tryAcquire()).isFalse();
        assertThat(lock.fence()).isZero();
    }

    @Test
    void skipsAdaptiveEvaluationWhenRedisIsUnavailable() {
        when(redisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenThrow(new RedisConnectionFailureException("down"));
        RedisAdaptiveEvaluationLock lock = newLock();

        assertThat(lock.tryAcquire()).isFalse();
        assertThat(FencingContext.currentFence()).isZero();
    }

    @Test
    void renewsOwnedLease() {
        when(redisTemplate.execute(any(), eq(List.of("test:adaptive:lock", "test:adaptive:epoch")),
                anyString(), anyString())).thenReturn(TOKEN);
        when(redisTemplate.execute(any(), eq(List.of("test:adaptive:lock")), anyString(), anyString()))
                .thenReturn(1L);
        RedisAdaptiveEvaluationLock lock = newLock();
        assertThat(lock.tryAcquire()).isTrue();

        assertThat(lock.renew()).isTrue();
    }

    @Test
    void releaseIsNoOpWhenLockWasNotAcquired() {
        RedisAdaptiveEvaluationLock lock = newLock();

        lock.release();

        verify(redisTemplate, never()).execute(any(), anyList(), anyString());
    }

    @Test
    void releasesOwnedLockAndClearsFence() {
        when(redisTemplate.execute(any(), eq(List.of("test:adaptive:lock", "test:adaptive:epoch")),
                anyString(), anyString())).thenReturn(TOKEN);
        RedisAdaptiveEvaluationLock lock = newLock();
        assertThat(lock.tryAcquire()).isTrue();

        lock.release();

        verify(redisTemplate).execute(any(), eq(List.of("test:adaptive:lock")), eq(TOKEN));
        assertThat(FencingContext.currentFence()).isZero();
    }

    private RedisAdaptiveEvaluationLock newLock() {
        return new RedisAdaptiveEvaluationLock(redisTemplate, properties, integrationProperties);
    }
}
