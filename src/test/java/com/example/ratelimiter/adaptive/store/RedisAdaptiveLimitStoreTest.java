package com.example.ratelimiter.adaptive.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.example.ratelimiter.adaptive.AdaptiveEngineProperties;
import com.example.ratelimiter.adaptive.lock.FencingContext;
import com.example.ratelimiter.config.RedisRateLimitProperties;

class RedisAdaptiveLimitStoreTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOperations;
    private RedisRateLimitProperties properties;
    private AdaptiveEngineProperties engineProperties;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        properties = new RedisRateLimitProperties();
        properties.setKeyPrefix("test");

        engineProperties = new AdaptiveEngineProperties();
        engineProperties.setMinLimit(1);
        engineProperties.setMaxLimit(100);
        engineProperties.setInitialLimit(5);
    }

    @AfterEach
    void clearFence() {
        FencingContext.clear();
    }

    @Test
    void readsVersionedLimitWrittenByAnotherInstance() {
        when(valueOperations.get("test:limit:current")).thenReturn("42|3");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.getState()).isEqualTo(new LimitState(42, 3));
    }

    @Test
    void readsFullSharedDecisionState() {
        when(valueOperations.get("test:limit:current")).thenReturn("42|3|5|4|2|99");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.getState()).isEqualTo(new LimitState(42, 3, 5, 4, 2, 99));
    }

    @Test
    void missingKeyWithUnconfirmedLocalStateDoesNotRestore() {
        when(valueOperations.get("test:limit:current")).thenReturn(null);
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.getCurrentLimit()).isEqualTo(5);
        verify(redisTemplate, never()).execute(any(), eq(List.of("test:limit:current", "test:limit:version-watermark")), any(), any(), any());
    }

    @Test
    void restoresMissingKeyFromAdvancedLocalSnapshotOnlyAfterObservedRead() {
        when(valueOperations.get("test:limit:current")).thenReturn("17|2|1|2|3|99");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);
        assertThat(store.getState()).isEqualTo(new LimitState(17, 2, 1, 2, 3, 99));

        when(valueOperations.get("test:limit:current")).thenReturn(null);
        when(redisTemplate.execute(any(),
                eq(List.of("test:limit:current", "test:limit:version-watermark")),
                eq("17|2|1|2|3|99"), eq("2"), eq("1")))
                .thenReturn("17|2|1|2|3|99");

        assertThat(store.getState()).isEqualTo(new LimitState(17, 2, 1, 2, 3, 99));
        verify(redisTemplate).execute(any(),
                eq(List.of("test:limit:current", "test:limit:version-watermark")),
                eq("17|2|1|2|3|99"), eq("2"), eq("1"));
    }

    @Test
    void doesNotBootstrapMissingKeyFromUnobservedStaleLocalSnapshot() {
        when(valueOperations.get("test:limit:current")).thenReturn(null);
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.getState()).isEqualTo(new LimitState(5, 0));
        verify(redisTemplate, never()).execute(any(), eq(List.of("test:limit:current", "test:limit:version-watermark")), any(), any(), any());
    }

    @Test
    void doesNotOverwriteNewerAuthoritativeStateDuringRestore() {
        when(valueOperations.get("test:limit:current")).thenReturn("5|1|0|0|0|-9223372036854775808");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);
        assertThat(store.getState().value()).isEqualTo(5);

        // local snapshot was observed (version 1). Redis key missing then another writer wins.
        when(valueOperations.get("test:limit:current")).thenReturn(null);
        when(redisTemplate.execute(any(),
                eq(List.of("test:limit:current", "test:limit:version-watermark")),
                eq("5|1|0|0|0|-9223372036854775808"), eq("1"), eq("1")))
                .thenReturn("7|2|0|0|0|-9223372036854775808");

        LimitState observed = store.getState();
        assertThat(observed).isEqualTo(new LimitState(7, 2, 0, 0, 0, Long.MIN_VALUE));
    }

    @Test
    void appliesVersionedUpdate() {
        when(redisTemplate.execute(any(), anyList(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn("100|1");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.updateState(0, 500)).isEqualTo(new LimitState(100, 1));
    }

    @Test
    void returnsCurrentStateWhenVersionIsStale() {
        when(redisTemplate.execute(any(), anyList(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn("7|4");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.updateState(0, 9)).isEqualTo(new LimitState(7, 4));
    }

    @Test
    void passesCurrentFenceToVersionedUpdate() {
        FencingContext.set(12L);
        when(redisTemplate.execute(any(),
                eq(List.of("test:limit:current", "test:limit:version-watermark", "test:adaptive:epoch")),
                eq("0"), eq("100"), eq("12"),
                eq("0"), eq("0"), eq("0"), eq("-9223372036854775808"), eq("1"), eq("5|0|0|0|0|-9223372036854775808"), eq("-1"), eq("0"))).thenReturn("100|1");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.updateState(0, 500)).isEqualTo(new LimitState(100, 1));
    }

    @Test
    void writesFullDecisionStateWithVersionedUpdate() {
        FencingContext.set(12L);
        when(redisTemplate.execute(any(),
                eq(List.of("test:limit:current", "test:limit:version-watermark", "test:adaptive:epoch")),
                eq("0"), eq("25"), eq("12"),
                eq("5"), eq("4"), eq("3"), eq("77"), eq("1"), eq("5|0|0|0|0|-9223372036854775808"), eq("-1"), eq("0")))
                .thenReturn("25|1|5|4|3|77");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.updateState(0, new LimitState(25, 0, 5, 4, 3, 77), 12L))
                .isEqualTo(new LimitState(25, 1, 5, 4, 3, 77));
    }

    @Test
    void retainsLastKnownLimitWhenRedisIsUnavailable() {
        when(valueOperations.get("test:limit:current")).thenReturn("17|2");
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);
        assertThat(store.getState()).isEqualTo(new LimitState(17, 2));

        when(valueOperations.get("test:limit:current"))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThat(store.getState()).isEqualTo(new LimitState(17, 2));
    }

    @Test
    void returnsLastKnownStateWhenWriteFails() {
        doThrow(new RedisConnectionFailureException("down"))
                .when(redisTemplate).execute(any(), anyList(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        RedisAdaptiveLimitStore store = new RedisAdaptiveLimitStore(redisTemplate, properties, engineProperties);

        assertThat(store.updateState(0, 25)).isEqualTo(new LimitState(5, 0));
    }
}
