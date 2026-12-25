package com.example.ratelimiter.api;

/**
 * Result of one outbound HTTP execution against a target API. Sensitive request
 * headers are never included.
 */
public record HttpExecutionResult(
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

    public static HttpExecutionResult failure(long latencyMs, String error) {
        return new HttpExecutionResult(0, "", false, "", false, null, latencyMs, false, 0, error);
    }
}
