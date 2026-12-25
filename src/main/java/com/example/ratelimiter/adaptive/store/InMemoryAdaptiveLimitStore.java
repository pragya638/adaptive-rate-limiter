package com.example.ratelimiter.adaptive.store;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-memory compare-and-set implementation used by tests and single-instance
 * deployments.
 */
public class InMemoryAdaptiveLimitStore implements AdaptiveLimitStore {

    private final AtomicReference<LimitState> state;
    private final int minLimit;
    private final int maxLimit;

    public InMemoryAdaptiveLimitStore(int initialLimit, int minLimit, int maxLimit) {
        if (minLimit < 1 || maxLimit < minLimit) {
            throw new IllegalArgumentException("Invalid adaptive limit bounds");
        }
        this.minLimit = minLimit;
        this.maxLimit = maxLimit;
        this.state = new AtomicReference<>(new LimitState(clamp(initialLimit), 0L));
    }

    @Override
    public LimitState getState() {
        return state.get();
    }

    @Override
    public LimitState updateState(long expectedVersion, int proposedLimit) {
        return updateState(expectedVersion, state.get().withValue(clamp(proposedLimit)), 0L);
    }

    @Override
    public LimitState updateState(long expectedVersion, LimitState desired, long fence) {
        Objects.requireNonNull(desired, "desired");
        while (true) {
            LimitState current = state.get();
            if (current.version() != expectedVersion) {
                return current;
            }
            LimitState next = new LimitState(clamp(desired.value()), expectedVersion + 1,
                    desired.consecutiveNormalWindows(), desired.consecutiveAnomalousWindows(),
                    desired.consecutiveGrowthWindows(), desired.lastProcessedWindowSequence());
            if (state.compareAndSet(current, next)) {
                return next;
            }
        }
    }

    private int clamp(int value) {
        return Math.max(minLimit, Math.min(maxLimit, value));
    }
}
