package com.example.ratelimiter.adaptive.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import com.example.ratelimiter.history.DashboardHistoryProperties;
import com.example.ratelimiter.history.DashboardHistoryService;
import com.example.ratelimiter.history.DashboardHistoryStore;
import com.example.ratelimiter.history.InMemoryDashboardHistoryStore;
import com.example.ratelimiter.monitoring.CompletedWindowStore;
import com.example.ratelimiter.monitoring.InMemoryMonitoringWindowSequenceAllocator;
import com.example.ratelimiter.monitoring.MonitoringWindowSequenceAllocator;
import com.example.ratelimiter.monitoring.RedisCompletedWindowStore;
import com.example.ratelimiter.monitoring.TrafficMetricsDto;
import com.example.ratelimiter.ratelimit.DynamicRateLimiter;
import com.example.ratelimiter.ratelimit.store.InMemoryCounterStore;
import com.example.ratelimiter.support.RedisTestServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

class PhaseDDurablePublicationIntegrationTest {

    private static RedisTestServer server;
    private static AdaptiveEngineProperties engineProperties;
    private static AdaptiveIntegrationProperties integrationProperties;
    private static ObjectMapper objectMapper;
    private static RedisRateLimitProperties properties;

    private final List<RedisAdaptiveEvaluationLock> locks = new ArrayList<>();

    @BeforeAll
    static void startRedis() {
        server = RedisTestServer.startOrNull();
        if (server == null) {
            return;
        }
        properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(server.keyPrefix("rl-phase-d-durable"));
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
    void acknowledgedDecisionWithFailedPublicationIsRecoveredAfterRestart() {
        Instance a = instance("a", anomalous());
        a.queue.publish(window(101L));
        AdaptiveStatusStore failingStatus = new FailFirstPublishStore(a.statusStore);
        a.schedulerWith(a.queue, a.lock, failingStatus, a.outboxStore).evaluate();

        assertThat(a.queue.size()).isZero();
        assertThat(a.outboxStore.pending()).hasSize(1);
        assertThat(a.statusStore.get()).isEmpty();
        AdaptiveStatusSnapshot pending = a.outboxStore.pending().get(0);
        assertThat(pending.windowSequence()).isEqualTo(101L);
        assertThat(pending.evaluatorInstanceId()).isNotBlank();

        Instance b = instance("b", anomalous());
        b.scheduler.evaluate();

        AdaptiveStatusSnapshot recovered = b.statusStore.get().orElseThrow();
        assertThat(recovered.windowSequence()).isEqualTo(101L);
        assertThat(recovered.evaluatorInstanceId()).isEqualTo(pending.evaluatorInstanceId());
        assertThat(recovered.leaderFence()).isGreaterThan(pending.leaderFence());
        assertThat(b.outboxStore.pending()).isEmpty();

        assertThat(a.statusStore.publishIfNewer(pending)).isFalse();
        assertThat(b.statusStore.get()).contains(recovered);
    }

    @Test
    void prepareFailureKeepsWindowUnackedAndRetryPublishesWithoutDuplicateHistory() {
        Instance a = instance("a", anomalous());
        FailingPrepareOutbox failingOutbox = new FailingPrepareOutbox(a.outboxStore, 1);
        AdaptiveEvaluationScheduler scheduler = a.schedulerWith(a.queue, a.lock, a.statusStore, failingOutbox);

        a.queue.publish(window(102L));
        scheduler.evaluate();

        assertThat(a.queue.size()).isEqualTo(1);
        assertThat(a.outboxStore.pending()).isEmpty();
        assertThat(a.statusStore.get()).isEmpty();
        assertThat(a.limitStore.getState().version()).isEqualTo(1L);
        assertThat(a.historyStore.snapshot().decisions()).isEmpty();

        scheduler.evaluate();

        assertThat(a.queue.size()).isZero();
        assertThat(a.outboxStore.pending()).isEmpty();
        assertThat(a.statusStore.get()).get()
                .satisfies(snapshot -> assertThat(snapshot.windowSequence()).isEqualTo(102L));
        assertThat(a.historyStore.snapshot().decisions()).hasSize(1);

        a.queue.publish(window(102L));
        scheduler.evaluate();
        assertThat(a.historyStore.snapshot().decisions()).hasSize(1);
        assertThat(a.statusStore.get()).get()
                .satisfies(snapshot -> assertThat(snapshot.windowSequence()).isEqualTo(102L));
    }

    @Test
    void crashAfterDecisionAndPreparationBeforeAckIsCompletedByNextLeader() {
        Instance a = instance("a", anomalous());
        AdaptiveEvaluationScheduler crashingScheduler = a.schedulerWith(
                new CrashBeforeAckStore(a.queue), a.lock, a.statusStore, a.outboxStore);

        a.queue.publish(window(103L));
        crashingScheduler.evaluate();

        assertThat(a.queue.size()).isEqualTo(1);
        assertThat(a.outboxStore.pending()).hasSize(1);
        assertThat(a.statusStore.get()).isEmpty();
        assertThat(a.limitStore.getState().version()).isEqualTo(1L);
        assertThat(a.historyStore.snapshot().decisions()).hasSize(1);

        Instance b = instance("b", anomalous());
        b.scheduler.evaluate();

        assertThat(b.queue.size()).isZero();
        assertThat(b.outboxStore.pending()).isEmpty();
        assertThat(b.statusStore.get()).get()
                .satisfies(snapshot -> assertThat(snapshot.windowSequence()).isEqualTo(103L));
        assertThat(a.historyStore.snapshot().decisions()).hasSize(1);
    }

    @Test
    void historyIsRecordedBeforeQueueAcknowledgement() {
        Instance a = instance("a", anomalous());
        AckChecksHistoryStore queue = new AckChecksHistoryStore(a.queue, a.historyStore);
        AdaptiveEvaluationScheduler scheduler = a.schedulerWith(queue, a.lock, a.statusStore, a.outboxStore);

        a.queue.publish(window(104L));
        scheduler.evaluate();

        assertThat(a.statusStore.get()).get()
                .satisfies(snapshot -> assertThat(snapshot.windowSequence()).isEqualTo(104L));
        assertThat(a.historyStore.snapshot().decisions()).hasSize(1);
    }

    @Test
    void outboxPrepareIsIdempotentAndRemoveIsCompareAndDelete() {
        Instance a = instance("a", anomalous());
        AdaptiveStatusSnapshot snapshot = statusSnapshot(1L, 105L, 80, "instance-a");
        AdaptiveStatusOutboxStore outbox = a.outboxStore;

        assertThat(outbox.prepare(snapshot)).isTrue();
        assertThat(outbox.prepare(snapshot)).isTrue();
        assertThat(outbox.pending()).hasSize(1);
        assertThat(outbox.remove(statusSnapshot(1L, 105L, 70, "instance-a"))).isFalse();
        assertThat(outbox.pending()).hasSize(1);
        assertThat(outbox.remove(snapshot)).isTrue();
        assertThat(outbox.pending()).isEmpty();
    }

    private Instance instance(String name, AnomalyAssessmentProvider provider) {
        RedisRateLimitProperties instanceProperties = new RedisRateLimitProperties();
        instanceProperties.setKeyPrefix(properties.getKeyPrefix());
        instanceProperties.setFailureLogIntervalSeconds(1);

        RedisAdaptiveLimitStore limitStore = new RedisAdaptiveLimitStore(
                server.template(), instanceProperties, engineProperties);
        limitStore.getState();
        MonitoringWindowSequenceAllocator allocator = new InMemoryMonitoringWindowSequenceAllocator();
        allocator.initializeFromLastProcessed(limitStore.getState().lastProcessedWindowSequence());
        RedisCompletedWindowStore queue = new RedisCompletedWindowStore(
                server.template(), instanceProperties, objectMapper, allocator);
        RedisAdaptiveStatusStore statusStore = new RedisAdaptiveStatusStore(
                server.template(), instanceProperties, objectMapper);
        RedisAdaptiveStatusOutboxStore outboxStore = new RedisAdaptiveStatusOutboxStore(
                server.template(), instanceProperties, objectMapper);
        RedisAdaptiveEvaluationLock lock = new RedisAdaptiveEvaluationLock(
                server.template(), instanceProperties, integrationProperties);
        locks.add(lock);

        Clock clock = Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), java.time.ZoneOffset.UTC);
        DashboardHistoryProperties historyProperties = new DashboardHistoryProperties();
        DashboardHistoryStore historyStore = new InMemoryDashboardHistoryStore(historyProperties);
        DashboardHistoryService historyService = new DashboardHistoryService(
                historyStore, historyProperties, clock);

        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(engineProperties, clock, limitStore);
        DynamicRateLimiter limiter = new DynamicRateLimiter(1, 1000, Duration.ofSeconds(30), clock,
                new InMemoryCounterStore(), limitStore);
        AdaptiveLimitAdvisor advisor = new AdaptiveLimitAdvisor(
                engine, limiter, integrationProperties, clock, statusStore);
        AdaptiveEvaluationScheduler scheduler = new AdaptiveEvaluationScheduler(
                queue, provider, advisor, lock, historyService, statusStore, outboxStore,
                new MetricsToFeaturesMapper());
        return new Instance(name, limitStore, statusStore, outboxStore, queue, lock, advisor,
                scheduler, historyStore, historyService, provider);
    }

    private static AnomalyAssessmentProvider anomalous() {
        return traffic -> new AnomalyAssessment(true, 0.9, "anomaly", "IsolationForest");
    }

    private static TrafficMetricsDto window(long sequence) {
        Instant end = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(sequence);
        return new TrafficMetricsDto(
                70L, 70L, 30L, 0.3, 100.0, 50.0, end,
                100L, 70L, 30L, 0.3, sequence, end.minusSeconds(30), end, 30.0);
    }

    private static AdaptiveStatusSnapshot statusSnapshot(long fence, long sequence, int limit,
            String instanceId) {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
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
                        "ANOMALY_DETECTED", "phase-d", now),
                new AdaptiveStatusSnapshot.AnomalySnapshot(true, true, 0.9, "anomaly", "IsolationForest"),
                new AdaptiveStatusSnapshot.TrafficSnapshot(sequence, now.minusSeconds(30), now, 30.0,
                        100L, 70L, 30L, 0.3, 2.0, 2.5),
                new AdaptiveStatusSnapshot.FeatureVectorSnapshot(2.0, 0.3, 1.0, 100L));
    }

    private record Instance(String name, RedisAdaptiveLimitStore limitStore, AdaptiveStatusStore statusStore,
            RedisAdaptiveStatusOutboxStore outboxStore, RedisCompletedWindowStore queue,
            RedisAdaptiveEvaluationLock lock, AdaptiveLimitAdvisor advisor,
            AdaptiveEvaluationScheduler scheduler, DashboardHistoryStore historyStore,
            DashboardHistoryService historyService, AnomalyAssessmentProvider provider) {

        AdaptiveEvaluationScheduler schedulerWith(CompletedWindowStore queueOverride,
                AdaptiveEvaluationLock lockOverride, AdaptiveStatusStore statusOverride,
                AdaptiveStatusOutboxStore outboxOverride) {
            return new AdaptiveEvaluationScheduler(queueOverride, provider, advisor, lockOverride,
                    historyService, statusOverride, outboxOverride, new MetricsToFeaturesMapper());
        }
    }

    private static final class FailingPrepareOutbox implements AdaptiveStatusOutboxStore {

        private final AdaptiveStatusOutboxStore delegate;
        private final AtomicInteger failures;

        FailingPrepareOutbox(AdaptiveStatusOutboxStore delegate, int failures) {
            this.delegate = delegate;
            this.failures = new AtomicInteger(failures);
        }

        @Override
        public boolean prepare(AdaptiveStatusSnapshot snapshot) {
            if (failures.getAndDecrement() > 0) {
                return false;
            }
            return delegate.prepare(snapshot);
        }

        @Override
        public List<AdaptiveStatusSnapshot> pending() {
            return delegate.pending();
        }

        @Override
        public boolean remove(AdaptiveStatusSnapshot snapshot) {
            return delegate.remove(snapshot);
        }
    }

    private static final class FailFirstPublishStore implements AdaptiveStatusStore {

        private final AdaptiveStatusStore delegate;
        private final AtomicInteger failures = new AtomicInteger(1);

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
            if (failures.getAndDecrement() > 0) {
                throw new IllegalStateException("Simulated status publication failure");
            }
            return delegate.publishIfNewer(snapshot);
        }

        @Override
        public void clear() {
            delegate.clear();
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
            throw new IllegalStateException("Simulated process failure before queue acknowledgement");
        }

        @Override
        public List<Long> missingPayloadSequences() {
            return delegate.missingPayloadSequences();
        }
    }

    private static final class AckChecksHistoryStore implements CompletedWindowStore {

        private final CompletedWindowStore delegate;
        private final DashboardHistoryStore historyStore;

        AckChecksHistoryStore(CompletedWindowStore delegate, DashboardHistoryStore historyStore) {
            this.delegate = delegate;
            this.historyStore = historyStore;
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
            if (historyStore.snapshot().decisions().isEmpty()) {
                throw new AssertionError("History must be recorded before queue acknowledgement");
            }
            return delegate.ack(window, leaderStillValid);
        }

        @Override
        public List<Long> missingPayloadSequences() {
            return delegate.missingPayloadSequences();
        }
    }
}
