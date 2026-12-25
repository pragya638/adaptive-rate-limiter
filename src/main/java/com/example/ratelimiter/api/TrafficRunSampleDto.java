package com.example.ratelimiter.api;

import java.time.Instant;

/**
 * One attempted request in a traffic run. Bodies/credentials are never stored.
 */
public record TrafficRunSampleDto(
        int index,
        Instant attemptedAt,
        TrafficSource source,
        TrafficRunOutcome outcome,
        boolean allowed,
        int status,
        long latencyMs,
        boolean upstreamRateLimited,
        long retryAfterSeconds,
        int effectiveLimit,
        Double ewmaRequestRate,
        Double anomalyScore,
        String anomalyLabel,
        String decisionAction,
        String decisionReason,
        String error) {
}
