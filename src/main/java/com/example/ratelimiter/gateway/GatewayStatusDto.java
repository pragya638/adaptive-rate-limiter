package com.example.ratelimiter.gateway;

/** Read-only gateway configuration exposed to the dashboard. */
public record GatewayStatusDto(
        boolean enabled,
        String prefix,
        boolean requireClientApiKey,
        int maxRequestBodyBytes,
        boolean forwardClientHeaders) {
}
