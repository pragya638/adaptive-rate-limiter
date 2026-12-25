package com.example.ratelimiter.adaptive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.example.ratelimiter.adaptive.store.AdaptiveStatusSnapshot;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusStore;
import com.example.ratelimiter.config.RateLimitProperties;
import com.example.ratelimiter.monitoring.MonitoringService;
import com.example.ratelimiter.monitoring.TrafficMetricsDto;

class AdaptiveStatusServiceTest {

    private AdaptiveLimitAdvisor advisor;
    private AdaptiveStatusStore statusStore;
    private ObjectProvider<AdaptiveLimitAdvisor> advisorProvider;
    private ObjectProvider<AdaptiveStatusStore> statusStoreProvider;
    private AdaptiveStatusService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        RateLimitProperties rateLimitProperties = new RateLimitProperties();
        rateLimitProperties.setMaxRequests(200);
        AdaptiveEngineProperties engineProperties = new AdaptiveEngineProperties();
        engineProperties.setMinLimit(1);
        engineProperties.setMaxLimit(500);
        engineProperties.setInitialLimit(100);

        MonitoringService monitoringService = mock(MonitoringService.class);
        when(monitoringService.getMetrics()).thenReturn(metrics(3));
        advisor = mock(AdaptiveLimitAdvisor.class);
        statusStore = mock(AdaptiveStatusStore.class);
        advisorProvider = mock(ObjectProvider.class);
        statusStoreProvider = mock(ObjectProvider.class);
        when(advisorProvider.getIfAvailable()).thenReturn(advisor);
        when(statusStoreProvider.getIfAvailable()).thenReturn(statusStore);

        service = new AdaptiveStatusService(rateLimitProperties, engineProperties, monitoringService,
                advisorProvider, statusStoreProvider, new com.example.ratelimiter.adaptive.mapping.MetricsToFeaturesMapper(), null);
    }

    @Test
    void prefersSharedStatusWhenItsSequenceIsNewer() {
        Instant now = Instant.parse("2026-01-01T00:00:30Z");
        AdaptiveStatusSnapshot shared = snapshot(3, 12, now, 78, "shared");
        when(statusStore.read()).thenReturn(new AdaptiveStatusStore.Read(
                Optional.of(shared), AdaptiveStatusStore.Source.REDIS_SHARED));
        stubLocal(now.minusSeconds(10), 5, 100, 0.1);

        AdaptiveStatusDto dto = service.snapshot();

        assertThat(dto.statusSource()).isEqualTo("REDIS_SHARED");
        assertThat(dto.currentLimit()).isEqualTo(100);
        assertThat(dto.lastDecision().appliedLimit()).isEqualTo(78);
        assertThat(dto.latestAnomaly().anomalyScore()).isEqualTo(0.9);
        assertThat(dto.latestFeatureVector().requestRate()).isEqualTo(3.2);
        assertThat(dto.trafficWindow().sequence()).isEqualTo(12L);
    }

    @Test
    void keepsLocalStatusWhenSharedSequenceIsOlder() {
        Instant now = Instant.parse("2026-01-01T00:00:30Z");
        AdaptiveStatusSnapshot shared = snapshot(2, 4, now, 70, "old");
        when(statusStore.read()).thenReturn(new AdaptiveStatusStore.Read(
                Optional.of(shared), AdaptiveStatusStore.Source.LOCAL_FALLBACK));
        stubLocal(now, 9, 95, 0.2);

        AdaptiveStatusDto dto = service.snapshot();

        assertThat(dto.statusSource()).isEqualTo("LOCAL_FALLBACK");
        assertThat(dto.lastDecision().appliedLimit()).isEqualTo(92);
        assertThat(dto.latestAnomaly().anomalyScore()).isEqualTo(0.2);
        assertThat(dto.latestFeatureVector().requestRate()).isEqualTo(100.0);
        assertThat(dto.trafficWindow().sequence()).isEqualTo(3L);
    }

    @Test
    void staticModeReportsSharedStatusSource() {
        Instant now = Instant.parse("2026-01-01T00:00:30Z");
        AdaptiveStatusSnapshot shared = snapshot(2, 8, now, 70, "shared");
        when(advisorProvider.getIfAvailable()).thenReturn(null);
        when(statusStore.read()).thenReturn(new AdaptiveStatusStore.Read(
                Optional.of(shared), AdaptiveStatusStore.Source.REDIS_SHARED));

        AdaptiveStatusDto dto = service.snapshot();

        assertThat(dto.enabled()).isFalse();
        assertThat(dto.mode()).isEqualTo("STATIC");
        assertThat(dto.statusSource()).isEqualTo("REDIS_SHARED");
        assertThat(dto.lastDecision().appliedLimit()).isEqualTo(70);
        assertThat(dto.trafficWindow().sequence()).isEqualTo(8L);
    }

    private void stubLocal(Instant evalAt, long processedSequence, int currentLimit, double anomalyScore) {
        when(advisor.getCurrentLimit()).thenReturn(currentLimit);
        when(advisor.getLastProcessedWindowSequence()).thenReturn(processedSequence);
        when(advisor.getLastEvaluationAt()).thenReturn(evalAt);
        when(advisor.getLastAdaptationAt()).thenReturn(evalAt);
        when(advisor.getLastDecision()).thenReturn(new AdaptiveDecision(
                DecisionAction.DECREASE_LIMIT, currentLimit, 92, "LOCAL", "local", evalAt));
        when(advisor.getLastAnomalyAssessment()).thenReturn(
                new AnomalyAssessment(true, anomalyScore, "local", "IsolationForest"));
        when(advisor.getLastTrafficAssessment()).thenReturn(
                new TrafficAssessment(100.0, 100.0, 0.01, 100L, 99L, 1L));
    }

    private static AdaptiveStatusSnapshot snapshot(long fence, long sequence, Instant now,
            int limit, String instanceId) {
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
                        "SHARED", "shared", now),
                new AdaptiveStatusSnapshot.AnomalySnapshot(true, true, 0.9, "shared", "IsolationForest"),
                new AdaptiveStatusSnapshot.TrafficSnapshot(sequence, now.minusSeconds(30), now, 30.0,
                        96L, 90L, 6L, 0.06, 3.2, 3.4),
                new AdaptiveStatusSnapshot.FeatureVectorSnapshot(3.2, 0.06, 1.0, 96L));
    }

    private static TrafficMetricsDto metrics(long sequence) {
        Instant end = Instant.parse("2026-01-01T00:00:30Z");
        return new TrafficMetricsDto(
                100L, 99L, 1L, 0.01, 100.0, 90.0, Instant.parse("2026-01-01T00:00:00Z"),
                100L, 99L, 1L, 0.01, sequence, end.minusSeconds(30), end, 30.0);
    }
}
