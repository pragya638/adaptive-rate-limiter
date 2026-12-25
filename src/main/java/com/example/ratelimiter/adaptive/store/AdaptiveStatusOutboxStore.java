package com.example.ratelimiter.adaptive.store;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Durable write-ahead store for shared adaptive status publications.
 *
 * <p>An entry is prepared before a completed window is acknowledged and is
 * removed only after the shared status store confirms publication or a newer
 * snapshot. Entries are keyed deterministically so repeated preparation and
 * restart recovery are idempotent.
 */
public interface AdaptiveStatusOutboxStore {

    boolean prepare(AdaptiveStatusSnapshot snapshot);

    List<AdaptiveStatusSnapshot> pending();

    boolean remove(AdaptiveStatusSnapshot snapshot);

    default int pendingCount() {
        return pending().size();
    }

    /**
     * Returns pending outbox count when the store can be read, or null when the
     * count is unknown (for example Redis unavailable). Callers should not treat
     * null as zero.
     */
    default Integer pendingCountOrNull() {
        try {
            return pendingCount();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    default Optional<AdaptiveStatusSnapshot> pendingFor(long windowSequence) {
        return pending().stream()
                .filter(snapshot -> snapshot.windowSequence() == windowSequence)
                .findFirst();
    }

    default Long oldestPendingSequenceOrNull() {
        try {
            return pending().stream().map(AdaptiveStatusSnapshot::windowSequence).min(Long::compareTo).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    default Instant oldestPendingPublishedAtOrNull() {
        try {
            return pending().stream().map(AdaptiveStatusSnapshot::publishedAt)
                    .filter(java.util.Objects::nonNull)
                    .min(java.util.Comparator.naturalOrder()).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
