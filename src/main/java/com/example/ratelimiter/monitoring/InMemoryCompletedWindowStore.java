package com.example.ratelimiter.monitoring;

import java.util.ArrayDeque;
import java.util.Deque;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local in-memory completed window buffer. Used in memory mode and as
 * Redis-outage fallback. Not shared across instances.
 */
public class InMemoryCompletedWindowStore implements CompletedWindowStore {

    static final int DEFAULT_MAX_PENDING_WINDOWS = 64;

    private static final Logger log = LoggerFactory.getLogger(InMemoryCompletedWindowStore.class);

    private final int maxPendingWindows;
    private final Deque<TrafficMetricsDto> windows = new ArrayDeque<>();

    public InMemoryCompletedWindowStore() {
        this(DEFAULT_MAX_PENDING_WINDOWS);
    }

    public InMemoryCompletedWindowStore(int maxPendingWindows) {
        if (maxPendingWindows < 1) {
            throw new IllegalArgumentException("maxPendingWindows must be at least 1");
        }
        this.maxPendingWindows = maxPendingWindows;
    }

    @Override
    public synchronized void publish(TrafficMetricsDto window) {
        if (window == null) {
            throw new IllegalArgumentException("window cannot be null");
        }
        if (windows.size() >= maxPendingWindows) {
            TrafficMetricsDto dropped = windows.removeFirst();
            log.warn("Dropping completed window sequence {} because the local evaluation buffer is full; cross-instance/window-loss guarantees are not provided in local mode",
                    dropped.getWindowSequence());
        }
        windows.addLast(window);
    }

    @Override
    public synchronized TrafficMetricsDto peekFirst() {
        return windows.peekFirst();
    }

    @Override
    public synchronized TrafficMetricsDto removeFirst() {
        return windows.pollFirst();
    }

    @Override
    public synchronized void ack(TrafficMetricsDto window) {
        if (window == null) {
            return;
        }
        TrafficMetricsDto first = windows.peekFirst();
        if (first != null && first.getWindowSequence() == window.getWindowSequence()) {
            windows.pollFirst();
        }
    }

    @Override
    public synchronized int size() {
        return windows.size();
    }

    @Override
    public synchronized void clear() {
        windows.clear();
    }
}
