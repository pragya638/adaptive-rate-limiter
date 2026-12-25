package com.example.ratelimiter.monitoring;

import java.util.List;
import java.util.function.BooleanSupplier;

public interface CompletedWindowStore {

    void publish(TrafficMetricsDto window);

    TrafficMetricsDto peekFirst();

    TrafficMetricsDto removeFirst();

    int size();

    void clear();

    default void ack(TrafficMetricsDto window) {
        removeFirst();
    }

    default boolean ack(TrafficMetricsDto window, BooleanSupplier leaderStillValid) {
        if (leaderStillValid != null && !leaderStillValid.getAsBoolean()) {
            return false;
        }
        ack(window);
        return true;
    }

    default List<Long> missingPayloadSequences() {
        return List.of();
    }

    default int drainFallbackToSharedStore() {
        return 0;
    }
}
