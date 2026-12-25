package com.example.ratelimiter.api;

/** Effective static limit configuration returned to clients. */
public record TargetLimitDto(
        String algorithm,
        int maxRequests,
        int windowSeconds,
        int burstCapacity) {

    public static TargetLimitDto from(TargetLimitConfig config) {
        return new TargetLimitDto(
                config.algorithm().name(),
                config.maxRequests(),
                config.windowSeconds(),
                config.burstCapacity());
    }
}
