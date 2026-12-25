package com.example.ratelimiter.api;

import java.time.Instant;
import java.util.Map;

/** API target as returned to the frontend. Header values are masked. */
public record ApiTargetDto(
        Long id,
        String name,
        String method,
        String url,
        Map<String, String> headers,
        Map<String, String> queryParams,
        String body,
        TargetLimitDto limit,
        Instant createdAt,
        Instant updatedAt) {
}
