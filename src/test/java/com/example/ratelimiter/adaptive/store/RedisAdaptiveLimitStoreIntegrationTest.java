package com.example.ratelimiter.adaptive.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.example.ratelimiter.adaptive.AdaptiveEngineProperties;
import com.example.ratelimiter.adaptive.lock.FencingContext;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.support.RedisTestServer;

class RedisAdaptiveLimitStoreIntegrationTest {

    private static RedisTestServer server;
    private static RedisRateLimitProperties redisProperties;
    private static AdaptiveEngineProperties engineProperties;

    @BeforeAll
    static void startRedis() {
        server = RedisTestServer.startOrNull();
        if (server == null) {
            return;
        }
        redisProperties = new RedisRateLimitProperties();
        redisProperties.setKeyPrefix(server.keyPrefix("rl-test-adaptive-store"));
        redisProperties.setTtlGrace(Duration.ZERO);

        engineProperties = new AdaptiveEngineProperties();
        engineProperties.setMinLimit(1);
        engineProperties.setMaxLimit(100);
        engineProperties.setInitialLimit(5);
    }

    @AfterAll
    static void stopRedis() {
        if (server != null) {
            server.close();
        }
    }

    @BeforeEach
    void reset() {
        Assumptions.assumeTrue(server != null, RedisTestServer.UNAVAILABLE_REASON);
        server.cleanNamespace();
        FencingContext.clear();
    }

    private RedisAdaptiveLimitStore newStore() {
        return new RedisAdaptiveLimitStore(server.template(), redisProperties, engineProperties);
    }

    private RedisAdaptiveLimitStore newStore(StringRedisTemplate template) {
        return new RedisAdaptiveLimitStore(template, redisProperties, engineProperties);
    }

    private String limitKey() {
        return redisProperties.getKeyPrefix() + ":limit:current";
    }

    private String watermarkKey() {
        return redisProperties.getKeyPrefix() + ":limit:version-watermark";
    }

    @Test
    void missingKeyRestorationIsConsistentAcrossInstances() {
        RedisAdaptiveLimitStore instanceA = newStore();
        RedisAdaptiveLimitStore instanceB = newStore();

        // 1. Two instances initially observe limit 5.
        assertThat(instanceA.getCurrentLimit()).isEqualTo(5);
        assertThat(instanceB.getCurrentLimit()).isEqualTo(5);

        // 2. One instance updates the shared Redis limit to 7.
        LimitState updated = instanceA.updateState(instanceA.getState().version(), 7);
        assertThat(updated.value()).isEqualTo(7);

        // 3. The other instance observes 7.
        assertThat(instanceB.getCurrentLimit()).isEqualTo(7);

        // 4. Redis key disappears.
        server.template().delete(limitKey());
        assertThat(server.template().opsForValue().get(limitKey())).isNull();

        // 5. An instance with an older local snapshot attempts restoration.
        RedisAdaptiveLimitStore staleLocal = new RedisAdaptiveLimitStore(server.template(), redisProperties, engineProperties);
        // staleLocal has never observed Redis; its local snapshot is initial (5, version 0).
        LimitState staleRestoreAttempt = staleLocal.getState();

        // 6. Stale local state must not overwrite newer authoritative state.
        // It may keep local fallback, but must not recreate missing key as 5/0.
        assertThat(staleRestoreAttempt.value()).isEqualTo(5);
        assertThat(server.template().opsForValue().get(limitKey())).isNull();

        // Existing instances that had observed newer state still observe 7 locally and can safely restore it.
        assertThat(instanceA.getCurrentLimit()).isEqualTo(7);
        assertThat(instanceB.getCurrentLimit()).isEqualTo(7);
        LimitState restoredByObservedInstance = instanceA.getState();
        assertThat(restoredByObservedInstance.value()).isEqualTo(7);
        assertThat(server.template().opsForValue().get(limitKey())).contains("7|");
        assertThat(instanceB.getCurrentLimit()).isEqualTo(7);
        assertThat(staleLocal.getCurrentLimit()).isEqualTo(7);
    }

    @Test
    void staleLocalSnapshotCannotOverwriteNewerAuthoritativeStateAfterRecreation() {
        RedisAdaptiveLimitStore instanceA = newStore();
        RedisAdaptiveLimitStore instanceB = newStore();
        assertThat(instanceA.getCurrentLimit()).isEqualTo(5);
        assertThat(instanceB.getCurrentLimit()).isEqualTo(5);
        assertThat(instanceA.updateState(instanceA.getState().version(), 7).value()).isEqualTo(7);
        assertThat(instanceB.getCurrentLimit()).isEqualTo(7);

        // Key disappears; stale instance (never observed Redis) must not restore old initial state.
        server.template().delete(limitKey());
        RedisAdaptiveLimitStore staleLocal = newStore();
        assertThat(staleLocal.getState().value()).isEqualTo(5);
        assertThat(server.template().opsForValue().get(limitKey())).isNull();

        // A newer authoritative state is restored/written by an instance that had observed it.
        assertThat(instanceA.getState().value()).isEqualTo(7);
        String authoritativeRaw = server.template().opsForValue().get(limitKey());
        assertThat(authoritativeRaw).startsWith("7|");

        // Stale instance observes authoritative state and must not overwrite it on read/update.
        assertThat(staleLocal.getState().value()).isEqualTo(7);
        LimitState rejected = staleLocal.updateState(0, 5);
        assertThat(rejected.value()).isEqualTo(7);
        assertThat(server.template().opsForValue().get(limitKey())).isEqualTo(authoritativeRaw);
    }

    @Test
    void confirmedOlderSnapshotCannotRestoreOverNewerVersionWatermark() {
        RedisAdaptiveLimitStore older = newStore();
        RedisAdaptiveLimitStore newer = newStore();
        assertThat(older.updateState(older.getState().version(), 7).value()).isEqualTo(7);
        assertThat(newer.getCurrentLimit()).isEqualTo(7);

        // older still has a confirmed snapshot at version 1/value 7; advance newer to version 2.
        assertThat(newer.updateState(newer.getState().version(), 9).value()).isEqualTo(9);
        assertThat(newer.getState().version()).isGreaterThanOrEqualTo(2);
        String newerRaw = server.template().opsForValue().get(limitKey());
        String watermark = server.template().opsForValue().get(watermarkKey());
        assertThat(newerRaw).startsWith("9|");
        assertThat(watermark).isNotNull();

        // Key disappears but watermark remains. Older confirmed snapshot must NOT restore.
        server.template().delete(limitKey());
        LimitState olderAttempt = older.getState();
        assertThat(olderAttempt.value()).isEqualTo(7); // local fallback
        assertThat(server.template().opsForValue().get(limitKey())).isNull();

        // Newer instance can restore its own confirmed snapshot.
        LimitState restored = newer.getState();
        assertThat(restored.value()).isEqualTo(9);
        assertThat(server.template().opsForValue().get(limitKey())).isEqualTo(newerRaw);

        // Older instance must now observe newer state, not overwrite it.
        assertThat(older.getState().value()).isEqualTo(9);
    }

    @Test
    void concurrentRestoreAndUpdateNeverRegressesBelowAuthoritativeValue() throws Exception {
        RedisAdaptiveLimitStore writer = newStore();
        assertThat(writer.updateState(writer.getState().version(), 7).value()).isEqualTo(7);

        RedisAdaptiveLimitStore stale = newStore(); // local 5/0, never observed
        RedisAdaptiveLimitStore current = newStore(); // will observe 7
        assertThat(current.getCurrentLimit()).isEqualTo(7);

        server.template().delete(limitKey());

        ExecutorService exec = Executors.newFixedThreadPool(3);
        try {
            CountDownLatch ready = new CountDownLatch(3);
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<LimitState> staleObserved = new AtomicReference<>();
            AtomicReference<LimitState> writerObserved = new AtomicReference<>();
            Future<?> staleRead = exec.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                staleObserved.set(stale.getState());
                return null;
            });
            Future<?> writerUpdate = exec.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                LimitState seen = current.getState();
                writerObserved.set(current.updateState(seen.version(), 9));
                return null;
            });
            Future<?> observerRead = exec.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                RedisAdaptiveLimitStore observer = newStore();
                observer.getCurrentLimit();
                return null;
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            staleRead.get(10, TimeUnit.SECONDS);
            writerUpdate.get(10, TimeUnit.SECONDS);
            observerRead.get(10, TimeUnit.SECONDS);

            LimitState finalState = newStore().getState();
            // No regression to stale initial snapshot as authoritative Redis state.
            assertThat(finalState.value()).isIn(7, 9);
            if (writerObserved.get() != null && writerObserved.get().value() == 9) {
                assertThat(finalState.value()).isEqualTo(9);
            }
            assertThat(staleObserved.get()).isNotNull();
            assertThat(finalState.value()).isNotEqualTo(5);
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void redisUnavailableThenRecoveryUsesLocalFallbackAndThenSharedState() {
        LettuceConnectionFactory badFactory = new LettuceConnectionFactory("127.0.0.1", 1);
        badFactory.setTimeout(100);
        badFactory.afterPropertiesSet();
        StringRedisTemplate badTemplate = new StringRedisTemplate(badFactory);
        badTemplate.afterPropertiesSet();
        try {
            RedisAdaptiveLimitStore unavailable = newStore(badTemplate);
            // 7. unavailable: keeps local fallback, no exception
            assertThat(unavailable.getCurrentLimit()).isEqualTo(5);
            assertThat(unavailable.updateState(0, 7)).isEqualTo(new LimitState(5, 0));

            // while unavailable instance is isolated, real Redis gets authoritative update
            RedisAdaptiveLimitStore healthy = newStore();
            assertThat(healthy.updateState(healthy.getState().version(), 7).value()).isEqualTo(7);

            // recovery / new healthy instance observes shared authoritative state
            RedisAdaptiveLimitStore recovered = newStore();
            assertThat(recovered.getCurrentLimit()).isEqualTo(7);
        } finally {
            badFactory.destroy();
        }
    }

    @Test
    void casAndFencingProtectConcurrentRestorationAndUpdates() {
        RedisAdaptiveLimitStore a = newStore();
        RedisAdaptiveLimitStore b = newStore();
        assertThat(a.getCurrentLimit()).isEqualTo(5);

        server.template().opsForValue().set(redisProperties.getKeyPrefix() + ":adaptive:epoch", "2");

        // wrong fence rejected
        FencingContext.set(1L);
        LimitState rejectedWrongFence = a.updateState(a.getState().version(), 9);
        assertThat(rejectedWrongFence.value()).isEqualTo(5);

        // correct fence accepted
        FencingContext.set(2L);
        LimitState accepted = a.updateState(a.getState().version(), 9);
        assertThat(accepted.value()).isEqualTo(9);
        assertThat(b.getCurrentLimit()).isEqualTo(9);

        // stale version rejected
        FencingContext.set(2L);
        LimitState staleVersion = b.updateState(0, 6);
        assertThat(staleVersion.value()).isEqualTo(9);

        // missing key + restoration by instance that observed state, then fenced CAS still works
        server.template().delete(limitKey());
        FencingContext.set(2L);
        LimitState seenAfterMissing = a.getState(); // restores from confirmed local snapshot
        assertThat(seenAfterMissing.value()).isEqualTo(9);
        LimitState updatedAfterRestore = a.updateState(seenAfterMissing.version(), 8);
        assertThat(updatedAfterRestore.value()).isEqualTo(8);
        assertThat(newStore().getCurrentLimit()).isEqualTo(8);

        FencingContext.clear();
    }
}
