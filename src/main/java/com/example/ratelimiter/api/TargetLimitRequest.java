package com.example.ratelimiter.api;

/** Partial limit configuration in create/update payloads; null fields keep current values. */
public record TargetLimitRequest(
        String algorithm,
        Integer maxRequests,
        Integer windowSeconds,
        Integer burstCapacity) {
}
