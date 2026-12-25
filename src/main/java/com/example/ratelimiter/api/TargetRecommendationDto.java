package com.example.ratelimiter.api;

import java.time.Instant;

/**
 * Advisory limit recommendation derived from a target's recent completed runs.
 *
 * <p>Recommendations are never applied automatically. Callers may apply the
 * suggested limit through the explicit apply endpoint.
 */
public record TargetRecommendationDto(
        Long targetId,
        String targetName,
        TargetRecommendationAction action,
        TargetLimitDto currentLimit,
        TargetLimitDto recommendedLimit,
        String reasonCode,
        String rationale,
        int runsAnalyzed,
        int attempts,
        int allowedRequests,
        int rejectedRequests,
        int upstreamRateLimited,
        int failedRequests,
        double rejectionRate,
        double upstreamRateLimitRate,
        double failureRate,
        long averageLatencyMs,
        String latestRunId,
        Instant generatedAt) {
}
