package com.example.ratelimiter.api;

/**
 * Response for a target connection test. {@code upstreamRateLimited} is true
 * when the external provider itself returned 429; it is deliberately separate
 * from our own platform decisions.
 */
public record ApiTestResultDto(
        int status,
        String statusText,
        boolean ok,
        String body,
        boolean bodyTruncated,
        String contentType,
        long latencyMs,
        boolean upstreamRateLimited,
        int redirectCount,
        String error) {

    public static ApiTestResultDto from(HttpExecutionResult result) {
        return new ApiTestResultDto(
                result.status(),
                result.statusText(),
                result.ok(),
                result.body(),
                result.bodyTruncated(),
                result.contentType(),
                result.latencyMs(),
                result.upstreamRateLimited(),
                result.redirectCount(),
                result.error());
    }
}
