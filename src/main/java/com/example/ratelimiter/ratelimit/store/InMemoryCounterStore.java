package com.example.ratelimiter.ratelimit.store;

import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * Original in-process counter implementation. Each key stores the current
 * window start and count, exactly like the pre-Redis limiters did.
 */
public class InMemoryCounterStore implements CounterStore {

    public static final int DEFAULT_MAX_KEYS = 100_000;

    private final int maxKeys;
    private final LinkedHashMap<String, WindowCounter> counters =
            new LinkedHashMap<>(16, 0.75f, true);

    public InMemoryCounterStore() {
        this(DEFAULT_MAX_KEYS);
    }

    public InMemoryCounterStore(int maxKeys) {
        if (maxKeys < 1) {
            throw new IllegalArgumentException("maxKeys must be >= 1");
        }
        this.maxKeys = maxKeys;
    }

    @Override
    public synchronized CounterIncrement increment(String clientKey, long windowStartEpochMillis, long windowMillis) {
        WindowCounter current = counters.get(clientKey);
        WindowCounter updated = current == null || current.windowStartEpochMillis() != windowStartEpochMillis
                ? new WindowCounter(windowStartEpochMillis, 1)
                : new WindowCounter(current.windowStartEpochMillis(), current.count() + 1);
        counters.put(clientKey, updated);
        evictIfNeeded();
        return new CounterIncrement(updated.count(), false, false);
    }

    @Override
    public synchronized void reset() {
        counters.clear();
    }

    private void evictIfNeeded() {
        Iterator<String> iterator = counters.keySet().iterator();
        while (counters.size() > maxKeys && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }

    private record WindowCounter(long windowStartEpochMillis, long count) {
    }
}
