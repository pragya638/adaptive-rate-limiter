package com.example.ratelimiter.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** Request to start a controlled traffic run against a saved target. */
public record TrafficRunRequest(
        TrafficRunMode mode,
        TrafficPattern pattern,
        @Min(1) @Max(5000) Integer requestCount,
        @Min(1) @Max(500) Integer concurrency,
        @Min(100) @Max(120000) Integer intervalMillis,
        @Min(1) @Max(600) Integer durationSeconds,
        @Min(1) @Max(200) Integer requestsPerSecond,
        Long seed) {

    public TrafficRunMode resolvedMode() {
        return mode == null ? TrafficRunMode.STATIC : mode;
    }

    public TrafficPattern resolvedPattern() {
        return pattern == null ? TrafficPattern.NORMAL : pattern;
    }

    public int resolvedRequestCount(int fallback, int max) {
        int value = requestCount == null ? fallback : requestCount;
        return Math.max(1, Math.min(max, value));
    }

    public int resolvedConcurrency() {
        return concurrency == null ? 1 : Math.max(1, Math.min(50, concurrency));
    }

    public int resolvedIntervalMillis(int fallback, int min, int max) {
        int value = intervalMillis == null ? fallback : intervalMillis;
        return Math.max(min, Math.min(max, value));
    }

    public int resolvedDurationSeconds() {
        return durationSeconds == null ? 0 : Math.max(0, Math.min(600, durationSeconds));
    }

    public Integer resolvedRequestsPerSecond() {
        return requestsPerSecond == null ? null : Math.max(1, Math.min(200, requestsPerSecond));
    }

    public Long resolvedSeed() {
        return seed;
    }
}
