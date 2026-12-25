package com.example.ratelimiter.adaptive;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ratelimiter.adaptive.lock.FencingContext;
import com.example.ratelimiter.adaptive.lock.RedisAdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.store.LimitState;
import com.example.ratelimiter.adaptive.store.RedisAdaptiveLimitStore;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.support.RedisTestServer;

class RedisAdaptiveCoordinationIntegrationTest {

    private static RedisTestServer server;
    private static RedisRateLimitProperties redisProperties;
    private static AdaptiveEngineProperties engineProperties;
    private static String keyPrefix;
    private static RedisAdaptiveLimitStore storeA;
    private static RedisAdaptiveLimitStore storeB;

    @BeforeAll
    static void startRedis() {
        server = RedisTestServer.startOrNull();
        if (server == null) {
            return;
        }
        keyPrefix = server.keyPrefix("rl-test-coordination");
        redisProperties = new RedisRateLimitProperties();
        redisProperties.setKeyPrefix(keyPrefix);
        redisProperties.setTtlGrace(Duration.ZERO);

        engineProperties = new AdaptiveEngineProperties();
        engineProperties.setMinLimit(1);
        engineProperties.setMaxLimit(100);
        engineProperties.setInitialLimit(20);
        engineProperties.setAnomalyConfirmationWindows(1);
        engineProperties.setRecoveryWindows(2);
        engineProperties.setRecoveryStep(1);
    }

    @AfterAll
    static void stopRedis() {
        if (server != null) {
            server.close();
        }
    }

    @BeforeEach
    void resetSharedState() {
        Assumptions.assumeTrue(server != null, RedisTestServer.UNAVAILABLE_REASON);
        server.cleanNamespace();
        storeA = new RedisAdaptiveLimitStore(server.template(), redisProperties, engineProperties);
        storeB = new RedisAdaptiveLimitStore(server.template(), redisProperties, engineProperties);
        storeA.getState();
    }

    @AfterEach
    void clearFence() {
        FencingContext.clear();
    }

    @Test
    void decisionStateIsSharedAcrossTwoInstances() {
        AdaptiveDecisionEngine engineA = new AdaptiveDecisionEngine(engineProperties, Clock.systemUTC(), storeA);
        AdaptiveDecisionEngine engineB = new AdaptiveDecisionEngine(engineProperties, Clock.systemUTC(), storeB);

        engineA.evaluate(anomalousTraffic(), anomalousAssessment(), 0L, 1L);
        LimitState afterA = storeB.getState();
        assertThat(afterA.version()).isEqualTo(1L);
        assertThat(afterA.consecutiveAnomalousWindows()).isEqualTo(1);
        assertThat(afterA.lastProcessedWindowSequence()).isEqualTo(1L);
        assertThat(afterA.value()).isLessThan(20);

        engineB.evaluate(normalTraffic(), normalAssessment(), 0L, 2L);
        LimitState afterB = storeA.getState();
        assertThat(afterB.version()).isEqualTo(2L);
        assertThat(afterB.consecutiveNormalWindows()).isEqualTo(1);
        assertThat(afterB.consecutiveAnomalousWindows()).isZero();
        assertThat(afterB.lastProcessedWindowSequence()).isEqualTo(2L);
    }

    @Test
    void concurrentDecisionsConvergeOnSharedState() throws Exception {
        AdaptiveDecisionEngine engineA = new AdaptiveDecisionEngine(engineProperties, Clock.systemUTC(), storeA);
        AdaptiveDecisionEngine engineB = new AdaptiveDecisionEngine(engineProperties, Clock.systemUTC(), storeB);
        int decisions = 20;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<AdaptiveDecision>> futures = new ArrayList<>();
            for (int i = 0; i < decisions; i++) {
                AdaptiveDecisionEngine engine = i % 2 == 0 ? engineA : engineB;
                futures.add(executor.submit(() -> {
                    start.await();
                    return engine.evaluate(normalTraffic(), normalAssessment());
                }));
            }
            start.countDown();
            for (Future<AdaptiveDecision> future : futures) {
                AdaptiveDecision decision = future.get();
                assertThat(decision.getProposedLimit()).isBetween(1, 100);
            }
        } finally {
            executor.shutdownNow();
        }

        LimitState fromA = storeA.getState();
        LimitState fromB = storeB.getState();
        assertThat(fromA).isEqualTo(fromB);
        assertThat(fromA.version()).isBetween(1L, (long) decisions);
        assertThat(fromA.consecutiveNormalWindows()).isBetween(1, decisions);
    }

    @Test
    void renewalKeepsLeaderValidAndFencedWriteSucceeds() throws InterruptedException {
        RedisAdaptiveEvaluationLock leader = lock(2);
        assertThat(leader.tryAcquire()).isTrue();
        long fence = leader.fence();

        Thread.sleep(1_200);
        assertThat(leader.renew()).isTrue();
        Thread.sleep(1_200);
        assertThat(leader.isValid()).isTrue();

        LimitState before = storeA.getState();
        LimitState desired = before.withValue(before.value() + 3).withCounters(1, 0, 0, 10L);
        LimitState result = storeA.updateState(before.version(), desired, fence);

        assertThat(result.version()).isEqualTo(before.version() + 1);
        assertThat(result.value()).isEqualTo(desired.value());
        assertThat(storeB.getState().lastProcessedWindowSequence()).isEqualTo(10L);
        leader.release();
    }

    @Test
    void staleLeaderFenceCannotOverwriteNewerDecision() throws InterruptedException {
        RedisAdaptiveEvaluationLock oldLeader = lock(2);
        assertThat(oldLeader.tryAcquire()).isTrue();
        long staleFence = oldLeader.fence();
        LimitState before = storeA.getState();

        RedisAdaptiveEvaluationLock newLeader = lock(2);
        Thread.sleep(2_200);
        assertThat(newLeader.tryAcquire()).isTrue();
        long freshFence = newLeader.fence();
        assertThat(freshFence).isGreaterThan(staleFence);

        LimitState desired = before.withValue(before.value() + 7).withCounters(9, 9, 9, 99L);
        LimitState rejected = storeA.updateState(before.version(), desired, staleFence);
        assertThat(rejected.version()).isEqualTo(before.version());
        assertThat(rejected.value()).isEqualTo(before.value());
        assertThat(storeB.getState().lastProcessedWindowSequence())
                .isEqualTo(before.lastProcessedWindowSequence());

        LimitState accepted = storeB.updateState(rejected.version(), desired, freshFence);
        assertThat(accepted.version()).isEqualTo(before.version() + 1);
        assertThat(accepted.value()).isEqualTo(desired.value());

        oldLeader.release();
        newLeader.release();
    }

    private static RedisAdaptiveEvaluationLock lock(long ttlSeconds) {
        com.example.ratelimiter.adaptive.AdaptiveIntegrationProperties integrationProperties =
                new com.example.ratelimiter.adaptive.AdaptiveIntegrationProperties();
        integrationProperties.setEvaluationLockTtlSeconds(ttlSeconds);
        return new RedisAdaptiveEvaluationLock(server.template(), redisProperties, integrationProperties);
    }

    private static TrafficAssessment anomalousTraffic() {
        return new TrafficAssessment(50.0, 50.0, 0.01, 1_000L, 990L, 10L);
    }

    private static TrafficAssessment normalTraffic() {
        return new TrafficAssessment(50.0, 50.0, 0.0, 1_000L, 1_000L, 0L, 100L, 0.0);
    }

    private static AnomalyAssessment anomalousAssessment() {
        return new AnomalyAssessment(true, 0.9, "anomaly", "IsolationForest");
    }

    private static AnomalyAssessment normalAssessment() {
        return new AnomalyAssessment(false, -0.1, "normal", "IsolationForest");
    }
}
