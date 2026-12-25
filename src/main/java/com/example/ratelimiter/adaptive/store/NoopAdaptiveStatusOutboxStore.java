package com.example.ratelimiter.adaptive.store;

import java.util.List;

/**
 * No-op outbox used when adaptive storage is in memory. There is no durable
 * shared status to recover in that mode.
 */
public class NoopAdaptiveStatusOutboxStore implements AdaptiveStatusOutboxStore {

    @Override
    public boolean prepare(AdaptiveStatusSnapshot snapshot) {
        return snapshot != null && snapshot.schemaVersion() == AdaptiveStatusSnapshot.SCHEMA_VERSION;
    }

    @Override
    public List<AdaptiveStatusSnapshot> pending() {
        return List.of();
    }

    @Override
    public boolean remove(AdaptiveStatusSnapshot snapshot) {
        return true;
    }
}
