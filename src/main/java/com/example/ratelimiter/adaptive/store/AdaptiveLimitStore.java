package com.example.ratelimiter.adaptive.store;

/**
 * Shared storage for the adaptive limit and its decision counters.
 */
public interface AdaptiveLimitStore {

    default int getCurrentLimit() {
        return getState().value();
    }

    LimitState getState();

    LimitState updateState(long expectedVersion, int proposedLimit);

    LimitState updateState(long expectedVersion, LimitState desired, long fence);

    default LimitState updateState(long expectedVersion, LimitState desired) {
        return updateState(expectedVersion, desired, 0L);
    }

    default boolean isProcessedSequence(long windowSequence) {
        return windowSequence != Long.MIN_VALUE
                && windowSequence <= getState().lastProcessedWindowSequence();
    }
}
