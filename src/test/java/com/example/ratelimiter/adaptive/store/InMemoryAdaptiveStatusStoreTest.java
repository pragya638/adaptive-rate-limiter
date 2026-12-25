package com.example.ratelimiter.adaptive.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class InMemoryAdaptiveStatusStoreTest {

    @Test
    void publishesNewerFenceAndSequence() {
        InMemoryAdaptiveStatusStore store = new InMemoryAdaptiveStatusStore();

        assertThat(store.publishIfNewer(snapshot(1, 5))).isTrue();
        assertThat(store.publishIfNewer(snapshot(2, 4))).isTrue();
        assertThat(store.get()).contains(snapshot(2, 4));
    }

    @Test
    void rejectsOlderFenceOrOlderSequence() {
        InMemoryAdaptiveStatusStore store = new InMemoryAdaptiveStatusStore();
        assertThat(store.publishIfNewer(snapshot(3, 10))).isTrue();

        assertThat(store.publishIfNewer(snapshot(2, 11))).isFalse();
        assertThat(store.publishIfNewer(snapshot(3, 9))).isFalse();
        assertThat(store.get()).contains(snapshot(3, 10));
    }

    @Test
    void rejectsDuplicateAndWrongSchema() {
        InMemoryAdaptiveStatusStore store = new InMemoryAdaptiveStatusStore();
        AdaptiveStatusSnapshot candidate = snapshot(1, 1);

        assertThat(store.publishIfNewer(candidate)).isTrue();
        assertThat(store.publishIfNewer(candidate)).isFalse();
        assertThat(store.publishIfNewer(new AdaptiveStatusSnapshot(999, Instant.now(), "bad", 9, 9,
                null, null, 1, null, null, null, null))).isFalse();
        assertThat(store.get()).contains(candidate);
    }

    @Test
    void clearRemovesSnapshot() {
        InMemoryAdaptiveStatusStore store = new InMemoryAdaptiveStatusStore();
        store.publishIfNewer(snapshot(1, 1));

        store.clear();

        assertThat(store.get()).isEmpty();
    }

    static AdaptiveStatusSnapshot snapshot(long fence, long sequence) {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        return new AdaptiveStatusSnapshot(
                AdaptiveStatusSnapshot.SCHEMA_VERSION,
                now,
                "instance-" + fence,
                fence,
                sequence,
                now,
                now,
                100,
                new AdaptiveStatusSnapshot.DecisionSnapshot("DECREASE_LIMIT", 100, 90,
                        "ANOMALY_DETECTED", "test", now),
                new AdaptiveStatusSnapshot.AnomalySnapshot(true, true, 0.8, "anomaly", "IsolationForest"),
                new AdaptiveStatusSnapshot.TrafficSnapshot(sequence, now.minusSeconds(30), now, 30.0,
                        100L, 90L, 10L, 0.1, 2.0, 2.5),
                new AdaptiveStatusSnapshot.FeatureVectorSnapshot(2.0, 0.1, 1.0, 100L));
    }
}
