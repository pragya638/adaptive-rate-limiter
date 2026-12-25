package com.example.ratelimiter.api;

import java.util.Map;

/** Ad-hoc connection test payload; the target is not persisted. */
public record ApiTestRequest(
        String method,
        String url,
        Map<String, String> headers,
        Map<String, String> queryParams,
        String body) {
}
