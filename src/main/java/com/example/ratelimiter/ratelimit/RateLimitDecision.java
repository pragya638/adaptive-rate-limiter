package com.example.ratelimiter.ratelimit;

/**
 * Immutable outcome of a rate-limit check.
 *
 * @param allowed           true when the request may be served
 * @param limit             configured maximum requests per window
 * @param remaining         requests left in the current window (never negative)
 * @param retryAfterSeconds seconds until the client may retry (0 when allowed)
 * @param degraded          true when the configured store could not be reached
 * @param failClosed        true when a degraded decision was produced by fail-closed mode
 * @param resetAfterSeconds seconds until the active budget/window resets
 */
public record RateLimitDecision(boolean allowed, int limit, int remaining, long retryAfterSeconds,
                                boolean degraded, boolean failClosed, long resetAfterSeconds) {

    public RateLimitDecision(boolean allowed, int limit, int remaining, long retryAfterSeconds,
            boolean degraded, boolean failClosed) {
        this(allowed, limit, remaining, retryAfterSeconds, degraded, failClosed,
                Math.max(0L, retryAfterSeconds));
    }
}
