package com.example.ratelimiter.gateway.adaptive;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class GatewayAdaptiveLimiterTest {

    private static final long TARGET_ID = 41L;

    @Test
    void ewmaSpikeDecreasesTheActiveLimit() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties());

        assertThat(limiter.effectiveLimit(TARGET_ID, 10)).isEqualTo(10);
        record(limiter, 5);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();

        GatewayAdaptiveStatusDto.TargetStatus first = target(limiter);
        assertThat(first.currentRequestRatePerSecond()).isEqualTo(5.0);
        assertThat(first.ewmaRequestRatePerSecond()).isEqualTo(5.0);
        assertThat(first.trend()).isEqualTo("INSUFFICIENT_DATA");
        assertThat(first.currentLimit()).isEqualTo(10);

        record(limiter, 20);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();

        GatewayAdaptiveStatusDto.TargetStatus afterSpike = target(limiter);
        assertThat(afterSpike.trend()).isEqualTo("RISING");
        assertThat(afterSpike.lastDecision()).isEqualTo("DECREASE_LIMIT");
        assertThat(afterSpike.currentLimit()).isEqualTo(5);
        assertThat(afterSpike.version()).isEqualTo(1L);
        assertThat(limiter.effectiveLimit(TARGET_ID, 10)).isEqualTo(5);
    }

    @Test
    void sustainedCalmWindowsRecoverTheLimitGradually() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveProperties properties = properties();
        properties.setDecreaseFactor(0.5);
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties);

        limiter.effectiveLimit(TARGET_ID, 10);
        record(limiter, 5);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();
        record(limiter, 20);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();
        assertThat(target(limiter).currentLimit()).isEqualTo(5);

        for (int i = 0; i < 2; i++) {
            record(limiter, 1);
            clock.advance(Duration.ofSeconds(1));
            limiter.evaluateNow();
            assertThat(target(limiter).currentLimit()).isEqualTo(5);
            assertThat(target(limiter).lastDecision()).isEqualTo("KEEP_LIMIT");
        }

        record(limiter, 1);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();

        GatewayAdaptiveStatusDto.TargetStatus recovered = target(limiter);
        assertThat(recovered.currentLimit()).isEqualTo(7);
        assertThat(recovered.lastDecision()).isEqualTo("INCREASE_LIMIT");
        assertThat(recovered.trend()).isEqualTo("FALLING");
        assertThat(limiter.effectiveLimit(TARGET_ID, 10)).isEqualTo(7);
    }

    @Test
    void initialLimitIsBoundedByTheTargetCeiling() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveProperties properties = properties();
        properties.setInitialLimit(50);
        properties.setMaxLimit(100);
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties);

        assertThat(limiter.effectiveLimit(TARGET_ID, 3)).isEqualTo(3);
        assertThat(target(limiter).configuredLimit()).isEqualTo(3);
        assertThat(target(limiter).currentLimit()).isEqualTo(3);
        assertThat(target(limiter).version()).isZero();
    }

    @Test
    void cooldownPreventsRepeatedDecreases() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveProperties properties = properties();
        properties.setCooldown(Duration.ofSeconds(10));
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties);

        limiter.effectiveLimit(TARGET_ID, 10);
        record(limiter, 5);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();
        record(limiter, 20);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();
        assertThat(target(limiter).currentLimit()).isEqualTo(5);

        record(limiter, 100);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();
        assertThat(target(limiter).currentLimit()).isEqualTo(5);
        assertThat(target(limiter).lastDecision()).isEqualTo("KEEP_LIMIT");
    }

    @Test
    void mlAnomalyDecreasesGraduallyFromFiveToOne() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveProperties properties = properties();
        properties.setObservationInterval(Duration.ofSeconds(30));
        properties.setCooldown(Duration.ofSeconds(30));
        properties.setMinLimit(1);
        properties.setMaxLimit(5);
        properties.setInitialLimit(5);
        properties.setDecreaseStep(1);
        properties.setDecreaseFactor(0.2);
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties);

        assertThat(limiter.effectiveLimit(TARGET_ID, 5)).isEqualTo(5);

        assertThat(limiter.applyAnomalyDecrease(TARGET_ID, 0.99, "anomaly one")).isTrue();
        assertThat(target(limiter).currentLimit()).isEqualTo(4);

        clock.advance(Duration.ofSeconds(30));
        assertThat(limiter.applyAnomalyDecrease(TARGET_ID, 0.99, "anomaly two")).isTrue();
        assertThat(target(limiter).currentLimit()).isEqualTo(3);

        clock.advance(Duration.ofSeconds(30));
        assertThat(limiter.applyAnomalyDecrease(TARGET_ID, 0.99, "anomaly three")).isTrue();
        assertThat(target(limiter).currentLimit()).isEqualTo(2);

        clock.advance(Duration.ofSeconds(30));
        assertThat(limiter.applyAnomalyDecrease(TARGET_ID, 0.99, "anomaly four")).isTrue();
        assertThat(target(limiter).currentLimit()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(30));
        assertThat(limiter.applyAnomalyDecrease(TARGET_ID, 0.99, "anomaly five")).isFalse();
        assertThat(target(limiter).currentLimit()).isEqualTo(1);
    }

    @Test
    void untrackedTargetsFallBackToTheConfiguredLimit() {

        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveProperties properties = properties();
        properties.setMaxTrackedTargets(1);
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties);

        assertThat(limiter.effectiveLimit(TARGET_ID, 10)).isEqualTo(10);
        assertThat(limiter.effectiveLimit(TARGET_ID + 1, 7)).isEqualTo(7);
    }

    @Test
    void disabledControllerLeavesConfiguredLimitUntouched() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveProperties properties = properties();
        properties.setEnabled(false);
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties);

        record(limiter, 1000);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();

        assertThat(limiter.effectiveLimit(TARGET_ID, 9)).isEqualTo(9);
        assertThat(limiter.status().targets()).isEmpty();
    }

    @Test
    void staticModeKeepsBaselineAndSkipsAdaptiveDecisions() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveProperties properties = properties();
        properties.setMode(GatewayAdaptiveProperties.Mode.STATIC);
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties);

        assertThat(limiter.effectiveLimit(TARGET_ID, 10)).isEqualTo(10);
        record(limiter, 100);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();

        assertThat(limiter.effectiveLimit(TARGET_ID, 10)).isEqualTo(10);
        assertThat(limiter.status().targets()).isEmpty();
        assertThat(limiter.status().recentDecisions()).isEmpty();
    }

    @Test
    void decisionAuditCapturesPreviousAndNewLimit() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        GatewayAdaptiveLimiter limiter = newLimiter(clock, properties());

        limiter.effectiveLimit(TARGET_ID, 10);
        record(limiter, 5);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();
        record(limiter, 20);
        clock.advance(Duration.ofSeconds(1));
        limiter.evaluateNow();

        GatewayAdaptiveDecision decision = limiter.status().recentDecisions().get(0);
        assertThat(decision.targetId()).isEqualTo(TARGET_ID);
        assertThat(decision.previousLimit()).isEqualTo(10);
        assertThat(decision.newLimit()).isEqualTo(5);
        assertThat(decision.trend()).isEqualTo("RISING");
        assertThat(decision.reason()).contains("Rising traffic");
        assertThat(decision.currentRps()).isEqualTo(20.0);
        assertThat(decision.timestamp()).isNotNull();
    }

    private static GatewayAdaptiveLimiter newLimiter(MutableClock clock, GatewayAdaptiveProperties properties) {
        return new GatewayAdaptiveLimiter(properties, new InMemoryGatewayAdaptiveLimitStore(), clock);
    }

    private static GatewayAdaptiveProperties properties() {
        GatewayAdaptiveProperties properties = new GatewayAdaptiveProperties();
        properties.setEnabled(true);
        properties.setMode(GatewayAdaptiveProperties.Mode.ADAPTIVE);
        properties.setEwmaAlpha(0.5);
        properties.setObservationInterval(Duration.ofSeconds(1));
        properties.setCooldown(Duration.ZERO);
        properties.setMinLimit(1);
        properties.setMaxLimit(20);
        properties.setInitialLimit(10);
        properties.setIncreaseStep(2);
        properties.setDecreaseStep(10);
        properties.setDecreaseFactor(0.5);
        properties.setSpikeRatioThreshold(1.5);
        properties.setCalmRatioThreshold(0.75);
        properties.setRecoveryWindows(3);
        return properties;
    }

    private static void record(GatewayAdaptiveLimiter limiter, int requests) {
        for (int i = 0; i < requests; i++) {
            limiter.recordRequest(TARGET_ID, 10);
        }
    }

    private static GatewayAdaptiveStatusDto.TargetStatus target(GatewayAdaptiveLimiter limiter) {
        return limiter.status().targets().stream()
                .filter(target -> target.targetId() == TARGET_ID)
                .findFirst()
                .orElseThrow();
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
