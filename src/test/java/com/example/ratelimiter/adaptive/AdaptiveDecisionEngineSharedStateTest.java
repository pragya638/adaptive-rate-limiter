package com.example.ratelimiter.adaptive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ratelimiter.adaptive.store.AdaptiveLimitStore;
import com.example.ratelimiter.adaptive.store.InMemoryAdaptiveLimitStore;
import com.example.ratelimiter.adaptive.store.LimitState;
import com.example.ratelimiter.ratelimit.DynamicRateLimiter;
import com.example.ratelimiter.ratelimit.store.InMemoryCounterStore;

class AdaptiveDecisionEngineSharedStateTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-11-20T00:00:00Z"), ZoneOffset.UTC);

    private AdaptiveEngineProperties properties;

    @BeforeEach
    void setUp() {
        properties = new AdaptiveEngineProperties();
        properties.setMinLimit(1);
        properties.setMaxLimit(1000);
        properties.setInitialLimit(100);
        properties.setIncreaseStep(10);
        properties.setDecreaseStep(20);
        properties.setDecreaseFraction(0.2);
        properties.setHighErrorRateThreshold(0.1);
        properties.setSpikeRatioThreshold(2.0);
        properties.setGrowthRatioThreshold(1.2);
        properties.setAnomalyConfirmationWindows(1);
        properties.setGrowthConfirmationWindows(1);
    }

    @Test
    void usesSharedStoreAsTheAuthoritativeStartingLimit() {
        AdaptiveLimitStore sharedStore = new InMemoryAdaptiveLimitStore(70, 1, 1000);
        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(properties, CLOCK, sharedStore);

        assertThat(engine.getCurrentLimit()).isEqualTo(70);

        AdaptiveDecision decision = engine.evaluate(growthTraffic(), normalAnomaly());

        assertThat(decision.getAction()).isEqualTo(DecisionAction.INCREASE_LIMIT);
        assertThat(decision.getCurrentLimit()).isEqualTo(70);
        assertThat(decision.getProposedLimit()).isEqualTo(80);
        assertThat(sharedStore.getCurrentLimit()).isEqualTo(80);
        assertThat(new AdaptiveDecisionEngine(properties, CLOCK, sharedStore).getCurrentLimit()).isEqualTo(80);
    }

    @Test
    void reactsToExternalLimitChangeInsteadOfStaleLocalState() {
        AdaptiveLimitStore sharedStore = new InMemoryAdaptiveLimitStore(70, 1, 1000);
        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(properties, CLOCK, sharedStore);
        sharedStore.updateState(sharedStore.getState().version(), 50);

        AdaptiveDecision decision = engine.evaluate(steadyTraffic(), anomalous());

        assertThat(decision.getCurrentLimit()).isEqualTo(50);
        assertThat(decision.getProposedLimit()).isEqualTo(40);
        assertThat(sharedStore.getCurrentLimit()).isEqualTo(40);
    }

    @Test
    void sharesConfirmationCountersBetweenEngines() {
        properties.setGrowthConfirmationWindows(2);
        AdaptiveLimitStore sharedStore = new InMemoryAdaptiveLimitStore(100, 1, 1000);
        AdaptiveDecisionEngine first = new AdaptiveDecisionEngine(properties, CLOCK, sharedStore);
        AdaptiveDecisionEngine second = new AdaptiveDecisionEngine(properties, CLOCK, sharedStore);

        assertThat(first.evaluate(growthTraffic(), normalAnomaly(), 0L, 1L).getReasonCode())
                .isEqualTo("GROWTH_PENDING");
        AdaptiveDecision decision = second.evaluate(growthTraffic(), normalAnomaly(), 0L, 2L);

        assertThat(decision.getAction()).isEqualTo(DecisionAction.INCREASE_LIMIT);
        assertThat(decision.getProposedLimit()).isEqualTo(110);
        assertThat(sharedStore.getState().consecutiveGrowthWindows()).isEqualTo(2);
    }

    @Test
    void sharedSequenceSuppressesDuplicateWindowAcrossEngines() {
        AdaptiveLimitStore sharedStore = new InMemoryAdaptiveLimitStore(100, 1, 1000);
        AdaptiveDecisionEngine first = new AdaptiveDecisionEngine(properties, CLOCK, sharedStore);
        AdaptiveDecisionEngine second = new AdaptiveDecisionEngine(properties, CLOCK, sharedStore);

        first.evaluate(steadyTraffic(), normalAnomaly(), 0L, 5L);
        AdaptiveDecision duplicate = second.evaluate(steadyTraffic(), normalAnomaly(), 0L, 5L);

        assertThat(duplicate.getReasonCode()).isEqualTo("WINDOW_ALREADY_PROCESSED");
        assertThat(sharedStore.getState().lastProcessedWindowSequence()).isEqualTo(5L);
    }

    @Test
    void passesLeaderFenceToSharedStore() {
        AdaptiveLimitStore sharedStore = spy(new InMemoryAdaptiveLimitStore(100, 1, 1000));
        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(properties, CLOCK, sharedStore);

        engine.evaluate(steadyTraffic(), anomalous(), 42L, 1L);

        verify(sharedStore).updateState(anyLong(), any(LimitState.class), eq(42L));
    }

    @Test
    void advisorRecordsAdaptationWhenEngineAndLimiterShareStore() {
        AdaptiveLimitStore sharedStore = new InMemoryAdaptiveLimitStore(100, 1, 1000);
        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(properties, CLOCK, sharedStore);
        DynamicRateLimiter limiter = new DynamicRateLimiter(
                1, 1000, Duration.ofSeconds(30), CLOCK, new InMemoryCounterStore(), sharedStore);
        AdaptiveIntegrationProperties integrationProperties = new AdaptiveIntegrationProperties();
        integrationProperties.setCooldownSeconds(0);
        AdaptiveLimitAdvisor advisor = new AdaptiveLimitAdvisor(engine, limiter, integrationProperties, CLOCK);

        AdaptiveDecision decision = advisor.evaluateAndApply(steadyTraffic(), anomalous());

        assertThat(decision.getAction()).isEqualTo(DecisionAction.DECREASE_LIMIT);
        assertThat(decision.getCurrentLimit()).isEqualTo(100);
        assertThat(decision.getProposedLimit()).isEqualTo(80);
        assertThat(limiter.getCurrentLimit()).isEqualTo(80);
        assertThat(sharedStore.getCurrentLimit()).isEqualTo(80);
        assertThat(advisor.getLastAdaptationAt()).isEqualTo(CLOCK.instant());
    }

    private TrafficAssessment growthTraffic() {
        return new TrafficAssessment(100.0, 70.0, 0.01, 200L, 198L, 2L);
    }

    private TrafficAssessment steadyTraffic() {
        return new TrafficAssessment(50.0, 50.0, 0.01, 100L, 99L, 1L);
    }

    private AnomalyAssessment normalAnomaly() {
        return new AnomalyAssessment(false, -0.1, "normal", "IsolationForest");
    }

    private AnomalyAssessment anomalous() {
        return new AnomalyAssessment(true, 0.8, "anomaly", "IsolationForest");
    }
}
