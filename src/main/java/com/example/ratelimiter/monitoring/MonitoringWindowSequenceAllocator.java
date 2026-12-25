package com.example.ratelimiter.monitoring;

public interface MonitoringWindowSequenceAllocator {
    long nextSequence();
    default void initializeFromLastProcessed(long lastProcessedWindowSequence) {
        // no-op by default
    }

    default void reconcile() {
        // no-op by default
    }
}
