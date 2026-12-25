package com.example.ratelimiter.api;

/**
 * The recommendation snapshot the caller intends to apply.
 *
 * <p>The server recomputes the current recommendation and rejects the request
 * if this snapshot is stale, preventing a click on an old UI card from
 * applying a different limit.
 */
public record TargetRecommendationApplyRequest(
        TargetLimitDto expectedCurrentLimit,
        TargetLimitDto expectedRecommendedLimit,
        String expectedLatestRunId) {
}
