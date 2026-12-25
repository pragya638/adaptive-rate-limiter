package com.example.ratelimiter.api;

import java.util.Map;

/**
 * Create/update payload for a target API. Header values equal to the mask
 * ({@value #MASKED_SECRET}) keep the previously stored value on update.
 */
public record ApiTargetRequest(
        String name,
        String method,
        String url,
        Map<String, String> headers,
        Map<String, String> queryParams,
        String body,
        TargetLimitRequest limit) {

    public static final String MASKED_SECRET = "********";
}
