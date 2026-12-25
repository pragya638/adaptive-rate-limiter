package com.example.ratelimiter.adaptive.store;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-memory status store for memory mode and tests.
 */
public class InMemoryAdaptiveStatusStore implements AdaptiveStatusStore {

    private final AtomicReference<AdaptiveStatusSnapshot> snapshot = new AtomicReference<>();

    @Override
    public Optional<AdaptiveStatusSnapshot> get() {
        return Optional.ofNullable(snapshot.get());
    }

    @Override
    public synchronized boolean publishIfNewer(AdaptiveStatusSnapshot candidate) {
        if (candidate == null || candidate.schemaVersion() != AdaptiveStatusSnapshot.SCHEMA_VERSION) {
            return false;
        }
        AdaptiveStatusSnapshot current = snapshot.get();
        if (current == null || isNewer(candidate, current)) {
            snapshot.set(candidate);
            return true;
        }
        return false;
    }

    @Override
    public void clear() {
        snapshot.set(null);
    }

    static boolean isNewer(AdaptiveStatusSnapshot candidate, AdaptiveStatusSnapshot current) {
        if (candidate.leaderFence() != current.leaderFence()) {
            return candidate.leaderFence() > current.leaderFence();
        }
        return candidate.windowSequence() > current.windowSequence();
    }
}
