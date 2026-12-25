package com.example.ratelimiter.api;

import java.util.List;

public record DatasetReplayStartRequest(
        Integer concurrency,
        Integer maxDurationSeconds) {

    public int resolvedConcurrency() {
        return concurrency == null ? 1 : Math.max(1, Math.min(10, concurrency));
    }

    public int resolvedMaxDurationSeconds() {
        return maxDurationSeconds == null ? 300 : Math.max(1, Math.min(300, maxDurationSeconds));
    }
}
