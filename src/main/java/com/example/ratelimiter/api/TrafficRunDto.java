package com.example.ratelimiter.api;

import java.time.Instant;
import java.util.List;

/** Snapshot of an asynchronous traffic run, including per-request samples. */
public record TrafficRunDto(
        String id,
        Long targetId,
        String targetName,
        TrafficRunMode mode,
        TrafficPattern pattern,
        TrafficSource source,
        TrafficRunStatus status,
        Instant startedAt,
        Instant finishedAt,
        int requestCount,
        int intervalMillis,
        int concurrency,
        int durationSeconds,
        Integer requestsPerSecond,
        int completedRequests,
        int allowedRequests,
        int rejectedRequests,
        int successfulRequests,
        int failedRequests,
        int upstreamRateLimited,
        long averageLatencyMs,
        int currentLimit,
        Integer baselineLimit,
        Double latestEwma,
        Double latestAnomalyScore,
        String latestAnomalyLabel,
        String latestDecision,
        String latestReason,
        List<TrafficRunSampleDto> samples,
        String error) {
}
