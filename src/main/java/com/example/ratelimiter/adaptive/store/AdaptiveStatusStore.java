package com.example.ratelimiter.adaptive.store;

import java.util.Optional;

/**
 * Shared adaptive status metadata for cross-instance visibility.
 */
public interface AdaptiveStatusStore {

    enum Source {
        NONE,
        REDIS_SHARED,
        LOCAL_FALLBACK,
        LOCAL_MEMORY
    }

    record Read(Optional<AdaptiveStatusSnapshot> snapshot, Source source) {
    }

    Optional<AdaptiveStatusSnapshot> get();

    boolean publishIfNewer(AdaptiveStatusSnapshot snapshot);

    default Read read() {
        return new Read(get(), Source.LOCAL_MEMORY);
    }

    default void clear() {
    }
}
