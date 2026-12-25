package com.example.ratelimiter.adaptive;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ratelimiter.adaptive.integration.AdaptiveEvaluationScheduler;
import com.example.ratelimiter.adaptive.lock.AdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.lock.FencingContext;
import com.example.ratelimiter.adaptive.lock.RedisAdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.store.AdaptiveLimitStore;
import com.example.ratelimiter.adaptive.store.LimitState;
import com.example.ratelimiter.adaptive.store.RedisAdaptiveLimitStore;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.monitoring.CompletedWindowStore;
import com.example.ratelimiter.monitoring.RedisCompletedWindowStore;
import com.example.ratelimiter.monitoring.TrafficMetricsDto;
import com.example.ratelimiter.ratelimit.DynamicRateLimiter;
import com.example.ratelimiter.ratelimit.store.InMemoryCounterStore;
import com.example.ratelimiter.support.RedisTestServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * Crash-after-commit-before-ack verification with real Redis, two independent
 * application instances and the production leader lock/fencing mechanism.
 */
class AdaptiveCrashRecoveryIntegrationTest {

    private static RedisTestServer server;
    private static RedisRateLimitProperties properties;
    private static AdaptiveEngineProperties engineProperties;
    private static AdaptiveIntegrationProperties integrationProperties;
    private static ObjectMapper objectMapper;

    private RedisCompletedWindowStore sharedQueue;
    private RedisAdaptiveLimitStore limitStoreA;
    private RedisAdaptiveLimitStore limitStoreB;
    private RedisAdaptiveEvaluationLock lockA;
    private RedisAdaptiveEvaluationLock lockB;

    @BeforeAll
    static void startRedis() {
        server = RedisTestServer.startOrNull();
        if (server == null) {
            return;
        }
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(server.keyPrefix("rl-b1-crash-recovery"));
        properties.setFailureLogIntervalSeconds(1);

        engineProperties = new AdaptiveEngineProperties();
        engineProperties.setMinLimit(1);
        engineProperties.setMaxLimit(1000);
        engineProperties.setInitialLimit(100);
        engineProperties.setIncreaseStep(10);
        engineProperties.setDecreaseStep(20);
        engineProperties.setDecreaseFraction(0.2);
        engineProperties.setAnomalyConfirmationWindows(1);
        engineProperties.setGrowthConfirmationWindows(1);

        integrationProperties = new AdaptiveIntegrationProperties();
        integrationProperties.setCooldownSeconds(0);
        integrationProperties.setEvaluationLockTtlSeconds(1);
    }

    @AfterAll
    static void stopRedis() {
        if (server != null) {
            server.close();
        }
    }

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(server != null, RedisTestServer.UNAVAILABLE_REASON);
        server.cleanNamespace();
        sharedQueue = new RedisCompletedWindowStore(server.template(), properties, objectMapper);
        limitStoreA = new RedisAdaptiveLimitStore(server.template(), properties, engineProperties);
        limitStoreB = new RedisAdaptiveLimitStore(server.template(), properties, engineProperties);
        limitStoreA.getState();
        lockA = new RedisAdaptiveEvaluationLock(server.template(), properties, integrationProperties);
        lockB = new RedisAdaptiveEvaluationLock(server.template(), properties, integrationProperties);
    }

    @AfterEach
    void tearDown() {
        FencingContext.clear();
        if (server != null) {
            server.cleanNamespace();
        }
    }

    @Test
    void committedDecisionIsNotAppliedTwiceWhenLeaderCrashesBeforeAck() throws InterruptedException {
        long sequence = 100L;
        AtomicInteger providerCallsB = new AtomicInteger();

        CompletedWindowStore crashingAckStore = new CrashBeforeAckStore(sharedQueue);
        AdaptiveEvaluationScheduler instanceA = scheduler(anomalousTrafficProvider(), limitStoreA,
                crashingAckStore, new NoReleaseLock(lockA));
        AnomalyAssessmentProvider failingProviderB = traffic -> {
            providerCallsB.incrementAndGet();
            throw new AssertionError("Instance B must not re-evaluate an already processed window");
        };
        AdaptiveEvaluationScheduler instanceB = scheduler(failingProviderB, limitStoreB, sharedQueue,
                new AlreadyHeldLock(lockB));

        sharedQueue.publish(window(sequence));

        instanceA.evaluate();

        long fenceA = lockA.fence();
        assertThat(fenceA).isPositive();
        LimitState afterCommit = limitStoreB.getState();
        assertThat(afterCommit.version()).isEqualTo(1L);
        assertThat(afterCommit.lastProcessedWindowSequence()).isEqualTo(sequence);
        assertThat(afterCommit.value()).isLessThan(engineProperties.getInitialLimit());
        assertThat(sharedQueue.size()).isEqualTo(1);

        Thread.sleep(1_500L);

        assertThat(lockB.tryAcquire()).isTrue();
        assertThat(lockB.fence()).isGreaterThan(fenceA);

        TrafficMetricsDto retrieved = sharedQueue.peekFirst();
        assertThat(retrieved).isNotNull();
        assertThat(retrieved.getWindowSequence()).isEqualTo(sequence);

        instanceB.evaluate();

        assertThat(providerCallsB.get()).isZero();
        assertThat(sharedQueue.size()).isZero();
        LimitState afterB = limitStoreA.getState();
        assertThat(afterB).isEqualTo(afterCommit);
        assertThat(afterB.version()).isEqualTo(afterCommit.version());

        lockB.release();
    }

    private static AdaptiveEvaluationScheduler scheduler(AnomalyAssessmentProvider provider,
            AdaptiveLimitStore store, CompletedWindowStore queue, AdaptiveEvaluationLock lock) {
        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(engineProperties, Clock.systemUTC(), store);
        AdaptiveLimitAdvisor advisor = new AdaptiveLimitAdvisor(engine, limiter(store),
                integrationProperties, Clock.systemUTC());
        return new AdaptiveEvaluationScheduler(queue, provider, advisor, lock);
    }

    private static DynamicRateLimiter limiter(AdaptiveLimitStore store) {
        return new DynamicRateLimiter(1, 1000, Duration.ofSeconds(30), Clock.systemUTC(),
                new InMemoryCounterStore(), store);
    }

    private static AnomalyAssessmentProvider anomalousTrafficProvider() {
        return traffic -> new AnomalyAssessment(true, 0.9, "anomaly", "IsolationForest");
    }

    private static TrafficMetricsDto window(long sequence) {
        Instant end = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(sequence);
        return new TrafficMetricsDto(
                70L, 70L, 30L, 0.3, 100.0, 50.0, end,
                100L, 70L, 30L, 0.3, sequence, end.minusSeconds(30), end, 30.0);
    }

    private static final class NoReleaseLock implements AdaptiveEvaluationLock {

        private final AdaptiveEvaluationLock delegate;

        NoReleaseLock(AdaptiveEvaluationLock delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean tryAcquire() {
            return delegate.tryAcquire();
        }

        @Override
        public void release() {
        }

        @Override
        public boolean renew() {
            return delegate.renew();
        }

        @Override
        public long fence() {
            return delegate.fence();
        }

        @Override
        public boolean isValid() {
            return delegate.isValid();
        }
    }

    private static final class AlreadyHeldLock implements AdaptiveEvaluationLock {

        private final AdaptiveEvaluationLock delegate;

        AlreadyHeldLock(AdaptiveEvaluationLock delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean tryAcquire() {
            return delegate.isValid() || delegate.tryAcquire();
        }

        @Override
        public void release() {
        }

        @Override
        public boolean renew() {
            return delegate.renew();
        }

        @Override
        public long fence() {
            return delegate.fence();
        }

        @Override
        public boolean isValid() {
            return delegate.isValid();
        }
    }

    private static final class CrashBeforeAckStore implements CompletedWindowStore {

        private final CompletedWindowStore delegate;

        CrashBeforeAckStore(CompletedWindowStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public void publish(TrafficMetricsDto window) {
            delegate.publish(window);
        }

        @Override
        public TrafficMetricsDto peekFirst() {
            return delegate.peekFirst();
        }

        @Override
        public TrafficMetricsDto removeFirst() {
            return delegate.removeFirst();
        }

        @Override
        public int size() {
            return delegate.size();
        }

        @Override
        public void clear() {
            delegate.clear();
        }

        @Override
        public boolean ack(TrafficMetricsDto window, BooleanSupplier leaderStillValid) {
            throw new IllegalStateException("Simulated instance failure after decision commit before queue ack");
        }

        @Override
        public List<Long> missingPayloadSequences() {
            return delegate.missingPayloadSequences();
        }
    }
}
