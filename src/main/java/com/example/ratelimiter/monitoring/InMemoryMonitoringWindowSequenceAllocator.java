package com.example.ratelimiter.monitoring;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Local monotonic allocator used in memory mode or as Redis-outage fallback.
 */
public class InMemoryMonitoringWindowSequenceAllocator implements MonitoringWindowSequenceAllocator {

    private final AtomicLong sequence = new AtomicLong(0L);

    @Override
    public synchronized void initializeFromLastProcessed(long lastProcessedWindowSequence) {
        if (lastProcessedWindowSequence == Long.MIN_VALUE) {
            return;
        }
        long floor = Math.max(0L, lastProcessedWindowSequence);
        sequence.updateAndGet(current -> Math.max(current, floor));
    }

    @Override
    public long nextSequence() {
        return sequence.incrementAndGet();
    }

    long current() {
        return sequence.get();
    }
}
