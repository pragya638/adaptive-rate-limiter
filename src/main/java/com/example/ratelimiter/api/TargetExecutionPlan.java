package com.example.ratelimiter.api;

import java.util.Map;

/** Immutable request snapshot used by background traffic runs. */
public record TargetExecutionPlan(
        Long targetId,
        String targetName,
        TargetMethod method,
        String url,
        Map<String, String> headers,
        Map<String, String> queryParams,
        String body,
        TargetLimitConfig limit) {

    public TargetExecutionPlan {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        queryParams = queryParams == null ? Map.of() : Map.copyOf(queryParams);
    }
}
