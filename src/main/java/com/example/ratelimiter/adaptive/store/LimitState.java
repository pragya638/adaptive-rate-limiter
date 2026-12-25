package com.example.ratelimiter.adaptive.store;

/**
 * Shared adaptive decision snapshot. The version is used for compare-and-set
 * updates; the counters move with the limit so every instance observes the same
 * confirmation history.
 */
public record LimitState(
        int value,
        long version,
        int consecutiveNormalWindows,
        int consecutiveAnomalousWindows,
        int consecutiveGrowthWindows,
        long lastProcessedWindowSequence) {

    public LimitState(int value, long version) {
        this(value, version, 0, 0, 0, Long.MIN_VALUE);
    }

    public LimitState withValue(int newValue) {
        return new LimitState(newValue, version, consecutiveNormalWindows,
                consecutiveAnomalousWindows, consecutiveGrowthWindows, lastProcessedWindowSequence);
    }

    public LimitState withCounters(int normal, int anomalous, int growth, long sequence) {
        return new LimitState(value, version, normal, anomalous, growth, sequence);
    }

    public LimitState withResetCounters() {
        return withCounters(0, 0, 0, lastProcessedWindowSequence);
    }
}
