package com.example.ratelimiter.api;

/**
 * Validated static limit configuration for one target.
 *
 * <p>{@code maxRequests} is the budget per {@code windowSeconds}. Token buckets
 * additionally allow a burst up to {@code burstCapacity}.
 */
public record TargetLimitConfig(
        TargetLimitAlgorithm algorithm,
        int maxRequests,
        int windowSeconds,
        int burstCapacity) {

    public static final int MAX_REQUESTS_LIMIT = 1_000_000;
    public static final int MAX_WINDOW_SECONDS = 3_600;

    public TargetLimitConfig {
        if (algorithm == null) {
            throw new IllegalArgumentException("Rate-limit algorithm is required.");
        }
        if (maxRequests < 1 || maxRequests > MAX_REQUESTS_LIMIT) {
            throw new IllegalArgumentException(
                    "maxRequests must be between 1 and " + MAX_REQUESTS_LIMIT + ".");
        }
        if (windowSeconds < 1 || windowSeconds > MAX_WINDOW_SECONDS) {
            throw new IllegalArgumentException(
                    "windowSeconds must be between 1 and " + MAX_WINDOW_SECONDS + ".");
        }
        if (burstCapacity < 1 || burstCapacity > MAX_REQUESTS_LIMIT) {
            throw new IllegalArgumentException(
                    "burstCapacity must be between 1 and " + MAX_REQUESTS_LIMIT + ".");
        }
    }

    public static TargetLimitConfig defaults() {
        return new TargetLimitConfig(TargetLimitAlgorithm.TOKEN_BUCKET, 10, 10, 10);
    }

    public long windowMillis() {
        return windowSeconds * 1000L;
    }

    public String signature() {
        return algorithm.name() + ':' + maxRequests + ':' + windowSeconds + ':' + burstCapacity;
    }
}
