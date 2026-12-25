package com.example.ratelimiter.gateway.adaptive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.support.RedisTestServer;

class RedisGatewayAdaptiveLimitStoreTest {

    private static RedisTestServer redis;

    @BeforeAll
    static void startRedis() {
        redis = RedisTestServer.startOrNull();
        assumeTrue(redis != null, RedisTestServer.UNAVAILABLE_REASON);
    }

    @AfterAll
    static void stopRedis() {
        if (redis != null) {
            redis.close();
        }
    }

    @BeforeEach
    void clean() {
        redis.cleanNamespace();
    }

    @Test
    void limitAndVersionAreSharedAcrossInstancesAndStaleWritesAreRejected() {
        RedisRateLimitProperties properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(redis.keyPrefix("gateway-adaptive"));
        RedisGatewayAdaptiveLimitStore first = new RedisGatewayAdaptiveLimitStore(redis.template(), properties);
        RedisGatewayAdaptiveLimitStore second = new RedisGatewayAdaptiveLimitStore(redis.template(), properties);

        GatewayAdaptiveLimitState initial = first.get(7L, 5, 1, 10);
        assertThat(initial.value()).isEqualTo(5);
        assertThat(initial.version()).isZero();

        GatewayAdaptiveLimitState updated = first.update(7L, initial.version(),
                initial.withValue(8, 1000L).withCounters(2, 1), 1, 10);
        assertThat(updated.value()).isEqualTo(8);
        assertThat(updated.version()).isEqualTo(1L);
        assertThat(updated.consecutiveNormalWindows()).isEqualTo(2);
        assertThat(updated.consecutiveGrowthWindows()).isEqualTo(1);
        assertThat(updated.lastChangedEpochMillis()).isEqualTo(1000L);

        GatewayAdaptiveLimitState visibleFromSecond = second.get(7L, 5, 1, 10);
        assertThat(visibleFromSecond).isEqualTo(updated);

        GatewayAdaptiveLimitState stale = second.update(7L, initial.version(),
                initial.withValue(2, 2000L), 1, 10);
        assertThat(stale).isEqualTo(updated);

        first.reset(7L);
        assertThat(second.get(7L, 5, 1, 10).value()).isEqualTo(5);
    }

    @Test
    void malformedSharedStateFallsBackToTheLastKnownLimit() {
        RedisRateLimitProperties properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(redis.keyPrefix("gateway-adaptive-malformed"));
        RedisGatewayAdaptiveLimitStore store = new RedisGatewayAdaptiveLimitStore(redis.template(), properties);

        GatewayAdaptiveLimitState initial = store.get(9L, 5, 1, 10);
        store.update(9L, initial.version(), initial.withValue(8, 1000L), 1, 10);
        redis.template().opsForValue().set(store.key(9L), "not-a-number|not-a-version|1|0|0");

        GatewayAdaptiveLimitState fallback = store.get(9L, 5, 1, 10);
        assertThat(fallback.value()).isEqualTo(8);
        assertThat(fallback.version()).isEqualTo(1L);
    }
}
