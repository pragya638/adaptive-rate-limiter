package com.example.ratelimiter.adaptive.store;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class InMemoryAdaptiveLimitStoreTest {

    @Test
    void appliesUpdateWhenVersionMatches() {
        InMemoryAdaptiveLimitStore store = new InMemoryAdaptiveLimitStore(5, 1, 100);

        assertThat(store.updateState(0, 20)).isEqualTo(new LimitState(20, 1));
        assertThat(store.getCurrentLimit()).isEqualTo(20);
    }

    @Test
    void rejectsUpdateWhenVersionIsStale() {
        InMemoryAdaptiveLimitStore store = new InMemoryAdaptiveLimitStore(5, 1, 100);
        store.updateState(0, 10);

        assertThat(store.updateState(0, 90)).isEqualTo(new LimitState(10, 1));
        assertThat(store.getCurrentLimit()).isEqualTo(10);
    }

    @Test
    void storesDecisionCountersAndSequenceWithTheLimit() {
        InMemoryAdaptiveLimitStore store = new InMemoryAdaptiveLimitStore(5, 1, 100);
        LimitState observed = store.getState();

        LimitState updated = store.updateState(observed.version(),
                observed.withValue(6).withCounters(3, 2, 1, 42L), 99L);

        assertThat(updated).isEqualTo(new LimitState(6, 1, 3, 2, 1, 42L));
        assertThat(store.getState().lastProcessedWindowSequence()).isEqualTo(42L);
    }

    @Test
    void limitOnlyUpdatePreservesDecisionCounters() {
        InMemoryAdaptiveLimitStore store = new InMemoryAdaptiveLimitStore(5, 1, 100);
        LimitState observed = store.getState();
        store.updateState(observed.version(), observed.withCounters(2, 1, 0, 7L), 0L);

        store.updateState(1, 9);

        assertThat(store.getState()).isEqualTo(new LimitState(9, 2, 2, 1, 0, 7L));
    }

    @Test
    void clampsProposedLimit() {
        InMemoryAdaptiveLimitStore store = new InMemoryAdaptiveLimitStore(5, 1, 100);

        assertThat(store.updateState(0, 500).value()).isEqualTo(100);
        assertThat(store.updateState(1, -3).value()).isEqualTo(1);
    }
}
