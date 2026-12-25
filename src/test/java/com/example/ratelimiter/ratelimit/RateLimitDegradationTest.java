package com.example.ratelimiter.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.example.ratelimiter.adaptive.store.InMemoryAdaptiveLimitStore;
import com.example.ratelimiter.ratelimit.store.CounterIncrement;
import com.example.ratelimiter.ratelimit.store.CounterStore;

class RateLimitDegradationTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-11-20T00:00:00Z"), ZoneOffset.UTC);
    private static final Duration WINDOW = Duration.ofSeconds(30);

    @Test
    void staticLimiterPropagatesDegradedFailOpenDecision() {
        StaticRateLimiter limiter = new StaticRateLimiter(5, WINDOW, CLOCK,
                new StubCounterStore(new CounterIncrement(1, true, false)));

        RateLimitDecision decision = limiter.tryAcquire("client");

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.degraded()).isTrue();
        assertThat(decision.failClosed()).isFalse();
    }

    @Test
    void staticLimiterPropagatesDegradedFailClosedDecision() {
        StaticRateLimiter limiter = new StaticRateLimiter(5, WINDOW, CLOCK,
                new StubCounterStore(new CounterIncrement(Long.MAX_VALUE, true, true)));

        RateLimitDecision decision = limiter.tryAcquire("client");

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.degraded()).isTrue();
        assertThat(decision.failClosed()).isTrue();
    }

    @Test
    void dynamicLimiterPropagatesDegradedDecision() {
        DynamicRateLimiter limiter = new DynamicRateLimiter(
                1, 10, WINDOW, CLOCK,
                new StubCounterStore(new CounterIncrement(1, true, false)),
                new InMemoryAdaptiveLimitStore(1, 1, 10));

        RateLimitDecision decision = limiter.tryAcquire("client");

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.degraded()).isTrue();
        assertThat(decision.failClosed()).isFalse();
    }

    private static final class StubCounterStore implements CounterStore {

        private final CounterIncrement result;

        private StubCounterStore(CounterIncrement result) {
            this.result = result;
        }

        @Override
        public CounterIncrement increment(String clientKey, long windowStartEpochMillis, long windowMillis) {
            return result;
        }

        @Override
        public void reset() {
        }
    }
}
