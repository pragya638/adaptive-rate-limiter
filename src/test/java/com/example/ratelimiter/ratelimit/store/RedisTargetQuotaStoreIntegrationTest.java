package com.example.ratelimiter.ratelimit.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.example.ratelimiter.api.TargetLimitAlgorithm;
import com.example.ratelimiter.api.TargetLimitConfig;
import com.example.ratelimiter.api.TargetRateLimiter;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.ratelimit.RateLimitDecision;
import com.example.ratelimiter.support.RedisTestServer;

class RedisTargetQuotaStoreIntegrationTest {

    private static final long TARGET_ID = 77L;

    private static RedisTestServer server;
    private static LettuceConnectionFactory secondConnectionFactory;
    private static TargetRateLimiter instanceA;
    private static TargetRateLimiter instanceB;
    private static RedisTargetQuotaStore storeB;

    @BeforeAll
    static void startRedis() {
        server = RedisTestServer.startOrNull();
        if (server == null) {
            return;
        }

        RedisRateLimitProperties properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(server.keyPrefix("target-quota"));
        properties.setTtlGrace(Duration.ZERO);

        secondConnectionFactory = new LettuceConnectionFactory(server.host(), server.port());
        secondConnectionFactory.afterPropertiesSet();
        StringRedisTemplate templateA = server.template();
        StringRedisTemplate templateB = new StringRedisTemplate(secondConnectionFactory);
        templateB.afterPropertiesSet();

        instanceA = new TargetRateLimiter(new RedisTargetQuotaStore(templateA, properties));
        storeB = new RedisTargetQuotaStore(templateB, properties);
        instanceB = new TargetRateLimiter(storeB);
    }

    @AfterAll
    static void stopRedis() {
        if (secondConnectionFactory != null) {
            secondConnectionFactory.destroy();
        }
        if (server != null) {
            server.close();
        }
    }

    @BeforeEach
    void cleanState() {
        Assumptions.assumeTrue(server != null, RedisTestServer.UNAVAILABLE_REASON);
        server.cleanNamespace();
    }

    @Test
    void fixedWindowQuotaIsSharedAcrossIndependentLimiterInstances() {
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 2, 60, 2);

        assertThat(instanceA.tryAcquire(TARGET_ID, "client", config).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "client", config).allowed()).isTrue();
        RateLimitDecision rejected = instanceA.tryAcquire(TARGET_ID, "client", config);

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.remaining()).isZero();
        assertThat(rejected.retryAfterSeconds()).isPositive();
    }

    @Test
    void clientQuotasRemainIsolatedAcrossInstances() {
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 1, 60, 1);

        assertThat(instanceA.tryAcquire(TARGET_ID, "first", config).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "second", config).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "first", config).allowed()).isFalse();
        assertThat(instanceA.tryAcquire(TARGET_ID, "second", config).allowed()).isFalse();
    }

    @Test
    void changedConfigurationStartsFromAFreshSharedBudget() {
        TargetLimitConfig first = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 1, 60, 1);
        TargetLimitConfig second = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 1, 61, 1);

        assertThat(instanceA.tryAcquire(TARGET_ID, "client", first).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "client", first).allowed()).isFalse();
        assertThat(instanceB.tryAcquire(TARGET_ID, "client", second).allowed()).isTrue();
    }

    @Test
    void effectiveLimitChangesAreSharedWithoutResettingTheBudget() {
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 10, 60, 10);

        assertThat(instanceA.tryAcquire(TARGET_ID, "client", config, 2).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "client", config, 2).allowed()).isTrue();
        assertThat(instanceA.tryAcquire(TARGET_ID, "client", config, 3).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "client", config, 3).allowed()).isFalse();
    }

    @Test
    void effectiveLimitCanExceedTheConfiguredTargetMaximumAcrossInstances() {
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 5, 60, 10);

        assertThat(instanceA.tryAcquire(TARGET_ID, "client", config, 8).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "client", config, 8).allowed()).isTrue();
        assertThat(instanceA.tryAcquire(TARGET_ID, "client", config, 8).limit()).isEqualTo(8);
        for (int i = 0; i < 5; i++) {
            assertThat(instanceB.tryAcquire(TARGET_ID, "client", config, 8).allowed()).isTrue();
        }
        assertThat(instanceA.tryAcquire(TARGET_ID, "client", config, 8).allowed()).isFalse();
    }

    @Test
    void slidingAndTokenBucketScriptsUseTheSameSharedQuota() {
        TargetLimitConfig sliding = new TargetLimitConfig(
                TargetLimitAlgorithm.SLIDING_WINDOW, 2, 60, 2);
        TargetLimitConfig token = new TargetLimitConfig(
                TargetLimitAlgorithm.TOKEN_BUCKET, 2, 60, 2);

        assertThat(instanceA.tryAcquire(TARGET_ID, "sliding", sliding).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "sliding", sliding).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "sliding", sliding).allowed()).isFalse();

        assertThat(instanceA.tryAcquire(TARGET_ID, "token", token).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "token", token).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "token", token).allowed()).isFalse();
    }

    @Test
    void resetFromOneInstanceDropsSharedQuotaState() {
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 1, 60, 1);

        assertThat(instanceA.tryAcquire(TARGET_ID, "client", config).allowed()).isTrue();
        assertThat(instanceB.tryAcquire(TARGET_ID, "client", config).allowed()).isFalse();

        storeB.reset(TARGET_ID);

        assertThat(instanceB.tryAcquire(TARGET_ID, "client", config).allowed()).isTrue();
    }
}
