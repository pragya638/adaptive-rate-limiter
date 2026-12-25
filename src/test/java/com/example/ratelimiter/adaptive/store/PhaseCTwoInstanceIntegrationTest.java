package com.example.ratelimiter.adaptive.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.example.ratelimiter.adaptive.AdaptiveDecisionEngine;
import com.example.ratelimiter.adaptive.AdaptiveEngineProperties;
import com.example.ratelimiter.adaptive.AdaptiveIntegrationProperties;
import com.example.ratelimiter.adaptive.AdaptiveLimitAdvisor;
import com.example.ratelimiter.adaptive.AnomalyAssessment;
import com.example.ratelimiter.adaptive.AnomalyAssessmentProvider;
import com.example.ratelimiter.adaptive.integration.AdaptiveEvaluationScheduler;
import com.example.ratelimiter.adaptive.lock.AdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.lock.FencingContext;
import com.example.ratelimiter.adaptive.lock.RedisAdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.mapping.MetricsToFeaturesMapper;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.monitoring.CompletedWindowStore;
import com.example.ratelimiter.monitoring.MonitoringWindowSequenceAllocator;
import com.example.ratelimiter.monitoring.RedisCompletedWindowStore;
import com.example.ratelimiter.monitoring.RedisMonitoringWindowSequenceAllocator;
import com.example.ratelimiter.monitoring.TrafficMetricsDto;
import com.example.ratelimiter.ratelimit.DynamicRateLimiter;
import com.example.ratelimiter.ratelimit.store.InMemoryCounterStore;
import com.example.ratelimiter.support.RedisTestServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

class PhaseCTwoInstanceIntegrationTest {

    private static RedisTestServer server;
    private static AdaptiveEngineProperties engineProperties;
    private static AdaptiveIntegrationProperties integrationProperties;
    private static ObjectMapper objectMapper;
    private static RedisRateLimitProperties properties;

    @TempDir
    static Path stateDirectory;

    private final List<RedisAdaptiveEvaluationLock> locks = new ArrayList<>();

    @BeforeAll
    static void startRedis() {
        server = RedisTestServer.startOrNull();
        if (server == null) {
            return;
        }
        properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(server.keyPrefix("rl-phase-c"));
        properties.setSequenceBlockSize(8);
        properties.setFailureLogIntervalSeconds(1);
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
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
        integrationProperties.setEvaluationLockTtlSeconds(30);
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
    }

    @AfterEach
    void tearDown() {
        for (RedisAdaptiveEvaluationLock lock : locks) {
            lock.release();
        }
        locks.clear();
        FencingContext.clear();
        if (server != null) {
            server.cleanNamespace();
        }
    }

    @Test
    void twoInstancesShareStatusAndDoNotEvaluateTheSameWindowTwice() {
        AtomicInteger callsA = new AtomicInteger();
        AtomicInteger callsB = new AtomicInteger();
        Instance a = instance("a", countingProvider(callsA, anomalousAssessment()));
        Instance b = instance("b", countingProvider(callsB, anomalousAssessment()));

        a.queue.publish(window(10L));
        assertThat(a.lock.tryAcquire()).isTrue();
        b.scheduler.evaluate();
        assertThat(callsB.get()).isZero();
        assertThat(a.queue.size()).isEqualTo(1);

        a.schedulerWith(a.queue, new AlreadyHeldLock(a.lock), a.statusStore).evaluate();

        AdaptiveStatusStore.Read statusFromA = a.statusStore.read();
        AdaptiveStatusStore.Read statusFromB = b.statusStore.read();
        assertThat(statusFromA.source()).isEqualTo(AdaptiveStatusStore.Source.REDIS_SHARED);
        assertThat(statusFromB.source()).isEqualTo(AdaptiveStatusStore.Source.REDIS_SHARED);
        assertThat(statusFromB.snapshot()).isEqualTo(statusFromA.snapshot());
        assertThat(statusFromA.snapshot()).get().satisfies(snapshot -> {
            assertThat(snapshot.windowSequence()).isEqualTo(10L);
            assertThat(snapshot.leaderFence()).isEqualTo(a.lock.fence());
            assertThat(snapshot.evaluatorInstanceId()).isNotBlank();
        });
        assertThat(callsA.get()).isEqualTo(1);
        assertThat(a.limitStore.getState().version()).isEqualTo(1L);
        assertThat(a.queue.size()).isZero();

        a.lock.release();
        b.scheduler.evaluate();
        assertThat(callsA.get()).isEqualTo(1);
        assertThat(callsB.get()).isZero();
        assertThat(b.limitStore.getState().version()).isEqualTo(1L);
    }

    @Test
    void failoverPromotesNewLeaderAndStaleLeaderCannotPublish() {
        AtomicInteger callsA = new AtomicInteger();
        AtomicInteger callsB = new AtomicInteger();
        Instance a = instance("a", countingProvider(callsA, anomalousAssessment()));
        Instance b = instance("b", countingProvider(callsB, anomalousAssessment()));

        assertThat(a.lock.tryAcquire()).isTrue();
        long fenceA = a.lock.fence();
        assertThat(a.statusStore.publishIfNewer(statusSnapshot(a, 20L, 80))).isTrue();

        deleteLeaderLock();
        assertThat(a.lock.isValid()).isFalse();
        assertThat(b.lock.tryAcquire()).isTrue();
        long fenceB = b.lock.fence();
        assertThat(fenceB).isGreaterThan(fenceA);
        assertThat(server.template().opsForValue().get(epochKey())).isEqualTo(Long.toString(fenceB));

        b.queue.publish(window(21L));
        b.schedulerWith(b.queue, new AlreadyHeldLock(b.lock), b.statusStore).evaluate();

        assertThat(callsB.get()).isEqualTo(1);
        AdaptiveStatusSnapshot promoted = b.statusStore.get().orElseThrow();
        assertThat(promoted.windowSequence()).isEqualTo(21L);
        assertThat(promoted.leaderFence()).isEqualTo(fenceB);
        assertThat(a.statusStore.publishIfNewer(statusSnapshot(a, 22L, 60))).isFalse();
        assertThat(a.statusStore.get()).contains(promoted);
        assertThat(a.limitStore.getState().lastProcessedWindowSequence()).isEqualTo(21L);
    }

    @Test
    void restartedInstanceRecoversSharedStateWithoutReplayingWindows() {
        AtomicInteger callsA = new AtomicInteger();
        AtomicInteger callsRestarted = new AtomicInteger();
        Instance a = instance("a", countingProvider(callsA, anomalousAssessment()));

        a.queue.publish(window(30L));
        a.schedulerWith(a.queue, new NoReleaseLock(a.lock), a.statusStore).evaluate();
        long fenceA = a.lock.fence();
        AdaptiveStatusSnapshot beforeRestart = a.statusStore.get().orElseThrow();

        Instance restarted = instance("restarted", countingProvider(callsRestarted, anomalousAssessment()));
        assertThat(restarted.limitStore.getState()).isEqualTo(a.limitStore.getState());
        assertThat(restarted.statusStore.read().source()).isEqualTo(AdaptiveStatusStore.Source.REDIS_SHARED);
        assertThat(restarted.statusStore.get()).contains(beforeRestart);
        assertThat(server.template().opsForValue().get(epochKey())).isEqualTo(Long.toString(fenceA));
        assertThat(restarted.lock.tryAcquire()).isFalse();
        assertThat(restarted.allocator.nextSequence()).isGreaterThan(30L);

        deleteLeaderLock();
        assertThat(restarted.lock.tryAcquire()).isTrue();
        assertThat(restarted.lock.fence()).isGreaterThan(fenceA);
        long nextSequence = restarted.allocator.nextSequence();
        restarted.queue.publish(window(nextSequence));
        restarted.schedulerWith(restarted.queue, new AlreadyHeldLock(restarted.lock), restarted.statusStore)
                .evaluate();

        assertThat(callsA.get()).isEqualTo(1);
        assertThat(callsRestarted.get()).isEqualTo(1);
        assertThat(restarted.limitStore.getState().version()).isEqualTo(2L);
        assertThat(restarted.limitStore.getState().lastProcessedWindowSequence()).isEqualTo(nextSequence);
        assertThat(restarted.statusStore.get()).get()
                .satisfies(snapshot -> assertThat(snapshot.windowSequence()).isEqualTo(nextSequence));
    }

    @Test
    void failureDuringEvaluationLeavesWindowForRetry() {
        AtomicInteger calls = new AtomicInteger();
        Instance a = instance("a", traffic -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("ML provider unavailable");
            }
            return anomalousAssessment();
        });

        a.queue.publish(window(40L));
        a.scheduler.evaluate();

        assertThat(calls.get()).isEqualTo(1);
        assertThat(a.queue.size()).isEqualTo(1);
        assertThat(a.limitStore.getState().version()).isZero();
        assertThat(a.statusStore.get()).isEmpty();

        a.scheduler.evaluate();

        assertThat(calls.get()).isEqualTo(2);
        assertThat(a.queue.size()).isZero();
        assertThat(a.limitStore.getState().version()).isEqualTo(1L);
        assertThat(a.statusStore.get()).get()
                .satisfies(snapshot -> assertThat(snapshot.windowSequence()).isEqualTo(40L));
    }

    @Test
    void failureBeforeAckIsDedupedByNextLeaderWithoutRepublishingStatus() {
        AtomicInteger callsA = new AtomicInteger();
        AtomicInteger callsB = new AtomicInteger();
        Instance a = instance("a", countingProvider(callsA, anomalousAssessment()));
        Instance b = instance("b", countingProvider(callsB, anomalousAssessment()));
        AdaptiveEvaluationScheduler crashingA = a.schedulerWith(
                new CrashBeforeAckStore(a.queue), new NoReleaseLock(a.lock), a.statusStore);

        a.queue.publish(window(50L));
        crashingA.evaluate();

        assertThat(callsA.get()).isEqualTo(1);
        assertThat(a.limitStore.getState().version()).isEqualTo(1L);
        assertThat(a.limitStore.getState().lastProcessedWindowSequence()).isEqualTo(50L);
        assertThat(a.queue.size()).isEqualTo(1);
        assertThat(a.statusStore.get()).isEmpty();

        deleteLeaderLock();
        assertThat(b.lock.tryAcquire()).isTrue();
        b.schedulerWith(b.queue, new AlreadyHeldLock(b.lock), b.statusStore).evaluate();

        assertThat(callsB.get()).isZero();
        assertThat(a.queue.size()).isZero();
        assertThat(b.limitStore.getState().version()).isEqualTo(1L);
        assertThat(b.statusStore.get()).isEmpty();
    }

    @Test
    void failureAfterAckIsFollowedByNewerStatusOnNextWindow() {
        AtomicInteger calls = new AtomicInteger();
        Instance a = instance("a", countingProvider(calls, anomalousAssessment()));
        AdaptiveStatusStore failingFirstPublish = new FailFirstPublishStore(a.statusStore);
        AdaptiveEvaluationScheduler scheduler = a.schedulerWith(a.queue, a.lock, failingFirstPublish);

        a.queue.publish(window(60L));
        scheduler.evaluate();

        assertThat(a.queue.size()).isZero();
        assertThat(a.limitStore.getState().version()).isEqualTo(1L);
        assertThat(a.statusStore.get()).isEmpty();

        a.queue.publish(window(61L));
        a.schedulerWith(a.queue, new AlreadyHeldLock(a.lock), failingFirstPublish).evaluate();

        assertThat(calls.get()).isEqualTo(2);
        assertThat(a.limitStore.getState().version()).isEqualTo(2L);
        assertThat(a.statusStore.get()).get()
                .satisfies(snapshot -> assertThat(snapshot.windowSequence()).isEqualTo(61L));
    }

    @Test
    void redisOutageFallbackDoesNotOverwriteRecoveredSharedStatus() {
        Instance a = instance("a", traffic -> anomalousAssessment());
        assertThat(a.lock.tryAcquire()).isTrue();
        assertThat(a.statusStore.publishIfNewer(statusSnapshot(a, 70L, 70))).isTrue();
        AdaptiveStatusSnapshot shared = a.statusStore.get().orElseThrow();

        AdaptiveStatusStore localFallback = new InMemoryAdaptiveStatusStore();
        AdaptiveStatusStore offline = new RedisAdaptiveStatusStore(
                brokenTemplate(), properties, objectMapper, localFallback);
        AdaptiveStatusStore.Read offlineRead = offline.read();
        assertThat(offlineRead.source()).isEqualTo(AdaptiveStatusStore.Source.LOCAL_FALLBACK);
        assertThat(offlineRead.snapshot()).isEmpty();
        assertThat(offline.publishIfNewer(statusSnapshot(999L, 999L, 10, "stale"))).isFalse();

        AdaptiveStatusStore recovered = new RedisAdaptiveStatusStore(
                server.template(), properties, objectMapper, localFallback);
        AdaptiveStatusStore.Read recoveredRead = recovered.read();
        assertThat(recoveredRead.source()).isEqualTo(AdaptiveStatusStore.Source.REDIS_SHARED);
        assertThat(recoveredRead.snapshot()).contains(shared);
        assertThat(recovered.publishIfNewer(statusSnapshot(999L, 999L, 10, "stale"))).isFalse();
        assertThat(a.statusStore.get()).contains(shared);
    }

    private Instance instance(String name, AnomalyAssessmentProvider provider) {
        Path statePath = stateDirectory.resolve(name + "-" + UUID.randomUUID() + ".properties");
        RedisRateLimitProperties instanceProperties = new RedisRateLimitProperties();
        instanceProperties.setKeyPrefix(properties.getKeyPrefix());
        instanceProperties.setSequenceBlockSize(properties.getSequenceBlockSize());
        instanceProperties.setFailureLogIntervalSeconds(properties.getFailureLogIntervalSeconds());
        instanceProperties.setSequenceStatePath(statePath.toString());

        RedisAdaptiveLimitStore limitStore = new RedisAdaptiveLimitStore(
                server.template(), instanceProperties, engineProperties);
        limitStore.getState();
        MonitoringWindowSequenceAllocator allocator = new RedisMonitoringWindowSequenceAllocator(
                server.template(), instanceProperties, statePath);
        allocator.initializeFromLastProcessed(limitStore.getState().lastProcessedWindowSequence());
        RedisCompletedWindowStore queue = new RedisCompletedWindowStore(
                server.template(), instanceProperties, objectMapper, allocator);
        AdaptiveStatusStore statusStore = new RedisAdaptiveStatusStore(
                server.template(), instanceProperties, objectMapper);
        RedisAdaptiveEvaluationLock lock = new RedisAdaptiveEvaluationLock(
                server.template(), instanceProperties, integrationProperties);
        locks.add(lock);

        Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(engineProperties, clock, limitStore);
        DynamicRateLimiter limiter = new DynamicRateLimiter(1, 1000, Duration.ofSeconds(30), clock,
                new InMemoryCounterStore(), limitStore);
        AdaptiveLimitAdvisor advisor = new AdaptiveLimitAdvisor(
                engine, limiter, integrationProperties, clock, statusStore);
        AdaptiveEvaluationScheduler scheduler = new AdaptiveEvaluationScheduler(
                queue, provider, advisor, lock, null, statusStore, new MetricsToFeaturesMapper());
        return new Instance(name, limitStore, statusStore, queue, allocator, lock, limiter, advisor, scheduler, provider);
    }

    private static AnomalyAssessmentProvider countingProvider(AtomicInteger calls, AnomalyAssessment assessment) {
        return traffic -> {
            calls.incrementAndGet();
            return assessment;
        };
    }

    private static AnomalyAssessment anomalousAssessment() {
        return new AnomalyAssessment(true, 0.9, "anomaly", "IsolationForest");
    }

    private static AdaptiveStatusSnapshot statusSnapshot(Instance instance, long sequence, int limit) {
        return statusSnapshot(instance.lock.fence(), sequence, limit, instance.name);
    }

    private static AdaptiveStatusSnapshot statusSnapshot(long fence, long sequence, int limit, String instanceId) {
        Instant now = Instant.parse("2026-12-01T00:00:00Z");
        return new AdaptiveStatusSnapshot(
                AdaptiveStatusSnapshot.SCHEMA_VERSION,
                now,
                instanceId,
                fence,
                sequence,
                now,
                now,
                limit,
                new AdaptiveStatusSnapshot.DecisionSnapshot("DECREASE_LIMIT", 100, limit,
                        "ANOMALY_DETECTED", "phase-c", now),
                new AdaptiveStatusSnapshot.AnomalySnapshot(true, true, 0.9, "anomaly", "IsolationForest"),
                new AdaptiveStatusSnapshot.TrafficSnapshot(sequence, now.minusSeconds(30), now, 30.0,
                        100L, 70L, 30L, 0.3, 2.0, 2.5),
                new AdaptiveStatusSnapshot.FeatureVectorSnapshot(2.0, 0.3, 1.0, 100L));
    }

    private static TrafficMetricsDto window(long sequence) {
        Instant end = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(sequence);
        return new TrafficMetricsDto(
                70L, 70L, 30L, 0.3, 100.0, 50.0, end,
                100L, 70L, 30L, 0.3, sequence, end.minusSeconds(30), end, 30.0);
    }

    private static void deleteLeaderLock() {
        server.template().delete(properties.getKeyPrefix() + ":adaptive:lock");
    }

    private static String epochKey() {
        return properties.getKeyPrefix() + ":adaptive:epoch";
    }

    private static org.springframework.data.redis.core.StringRedisTemplate brokenTemplate() {
        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory factory =
                new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory("127.0.0.1", 1);
        factory.setTimeout(200);
        factory.afterPropertiesSet();
        org.springframework.data.redis.core.StringRedisTemplate template =
                new org.springframework.data.redis.core.StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }

    private record Instance(String name, RedisAdaptiveLimitStore limitStore, AdaptiveStatusStore statusStore,
            RedisCompletedWindowStore queue, MonitoringWindowSequenceAllocator allocator,
            RedisAdaptiveEvaluationLock lock, DynamicRateLimiter limiter, AdaptiveLimitAdvisor advisor,
            AdaptiveEvaluationScheduler scheduler, AnomalyAssessmentProvider provider) {

        AdaptiveEvaluationScheduler schedulerWith(CompletedWindowStore consumedQueue,
                AdaptiveEvaluationLock lock, AdaptiveStatusStore statusStore) {
            return new AdaptiveEvaluationScheduler(consumedQueue, provider, advisor, lock,
                    null, statusStore, new MetricsToFeaturesMapper());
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
            throw new IllegalStateException("Simulated crash after decision commit before queue ack");
        }

        @Override
        public List<Long> missingPayloadSequences() {
            return delegate.missingPayloadSequences();
        }
    }

    private static final class FailFirstPublishStore implements AdaptiveStatusStore {

        private final AdaptiveStatusStore delegate;
        private final AtomicInteger failures = new AtomicInteger();

        FailFirstPublishStore(AdaptiveStatusStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public java.util.Optional<AdaptiveStatusSnapshot> get() {
            return delegate.get();
        }

        @Override
        public Read read() {
            return delegate.read();
        }

        @Override
        public boolean publishIfNewer(AdaptiveStatusSnapshot snapshot) {
            if (failures.getAndIncrement() == 0) {
                throw new IllegalStateException("Simulated status publish failure after ack");
            }
            return delegate.publishIfNewer(snapshot);
        }

        @Override
        public void clear() {
            delegate.clear();
        }
    }
}
