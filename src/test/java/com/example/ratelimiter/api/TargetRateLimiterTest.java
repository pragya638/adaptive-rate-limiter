package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.example.ratelimiter.ratelimit.RateLimitDecision;

class TargetRateLimiterTest {

    private static final long TARGET_ID = 7L;

    @Test
    void tokenBucketAllowsBurstThenRefills() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TargetRateLimiter limiter = new TargetRateLimiter(clock);
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.TOKEN_BUCKET, 2, 10, 2);

        RateLimitDecision first = limiter.tryAcquire(TARGET_ID, config);
        RateLimitDecision second = limiter.tryAcquire(TARGET_ID, config);
        RateLimitDecision third = limiter.tryAcquire(TARGET_ID, config);

        assertThat(first.allowed()).isTrue();
        assertThat(first.remaining()).isEqualTo(1);
        assertThat(second.allowed()).isTrue();
        assertThat(second.remaining()).isZero();
        assertThat(third.allowed()).isFalse();
        assertThat(third.retryAfterSeconds()).isGreaterThanOrEqualTo(1);

        clock.advance(Duration.ofSeconds(5));

        RateLimitDecision refilled = limiter.tryAcquire(TARGET_ID, config);
        assertThat(refilled.allowed()).isTrue();
        assertThat(refilled.remaining()).isZero();
    }

    @Test
    void fixedWindowResetsAtTheNextBoundary() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:01Z"));
        TargetRateLimiter limiter = new TargetRateLimiter(clock);
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 2, 10, 2);

        assertThat(limiter.tryAcquire(TARGET_ID, config).allowed()).isTrue();
        assertThat(limiter.tryAcquire(TARGET_ID, config).allowed()).isTrue();
        RateLimitDecision rejected = limiter.tryAcquire(TARGET_ID, config);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isEqualTo(9);

        clock.advance(Duration.ofSeconds(10));
        assertThat(limiter.tryAcquire(TARGET_ID, config).allowed()).isTrue();
    }

    @Test
    void slidingWindowReleasesPermitsAsTheyAgeOut() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TargetRateLimiter limiter = new TargetRateLimiter(clock);
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.SLIDING_WINDOW, 2, 10, 2);

        assertThat(limiter.tryAcquire(TARGET_ID, config).allowed()).isTrue();
        clock.advance(Duration.ofSeconds(5));
        assertThat(limiter.tryAcquire(TARGET_ID, config).allowed()).isTrue();
        clock.advance(Duration.ofSeconds(1));
        RateLimitDecision rejected = limiter.tryAcquire(TARGET_ID, config);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isEqualTo(4);

        clock.advance(Duration.ofSeconds(5));
        assertThat(limiter.tryAcquire(TARGET_ID, config).allowed()).isTrue();
        clock.advance(Duration.ofSeconds(1));
        assertThat(limiter.tryAcquire(TARGET_ID, config).allowed()).isFalse();
    }

    @Test
    void effectiveAdaptiveLimitChangesWithoutResettingTheBudget() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TargetRateLimiter limiter = new TargetRateLimiter(clock);
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 10, 60, 10);

        RateLimitDecision first = limiter.tryAcquire(TARGET_ID, "client", config, 2);
        RateLimitDecision second = limiter.tryAcquire(TARGET_ID, "client", config, 2);
        RateLimitDecision raised = limiter.tryAcquire(TARGET_ID, "client", config, 3);
        RateLimitDecision raisedAgain = limiter.tryAcquire(TARGET_ID, "client", config, 3);

        assertThat(first.allowed()).isTrue();
        assertThat(first.limit()).isEqualTo(2);
        assertThat(second.allowed()).isTrue();
        assertThat(raised.allowed()).isTrue();
        assertThat(raised.limit()).isEqualTo(3);
        assertThat(raisedAgain.allowed()).isFalse();
        assertThat(limiter.tryAcquire(TARGET_ID, "client", config, 1).allowed()).isFalse();
    }

    @Test
    void effectiveLimitCannotExceedTheConfiguredTargetMaximum() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TargetRateLimiter limiter = new TargetRateLimiter(clock);
        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.TOKEN_BUCKET, 2, 10, 5);

        RateLimitDecision decision = limiter.tryAcquire(TARGET_ID, "client", config, 100);

        assertThat(decision.limit()).isEqualTo(2);
        assertThat(decision.allowed()).isTrue();
        assertThat(decision.remaining()).isEqualTo(1);
    }

    @Test
    void changedConfigurationAndResetStartFromAFreshBudget() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TargetRateLimiter limiter = new TargetRateLimiter(clock);
        TargetLimitConfig oneToken = new TargetLimitConfig(
                TargetLimitAlgorithm.TOKEN_BUCKET, 1, 60, 1);
        TargetLimitConfig twoTokens = new TargetLimitConfig(
                TargetLimitAlgorithm.TOKEN_BUCKET, 1, 60, 2);

        assertThat(limiter.tryAcquire(TARGET_ID, oneToken).allowed()).isTrue();
        assertThat(limiter.tryAcquire(TARGET_ID, oneToken).allowed()).isFalse();
        assertThat(limiter.tryAcquire(TARGET_ID, twoTokens).allowed()).isTrue();

        limiter.reset(TARGET_ID);
        assertThat(limiter.tryAcquire(TARGET_ID, oneToken).allowed()).isTrue();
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
