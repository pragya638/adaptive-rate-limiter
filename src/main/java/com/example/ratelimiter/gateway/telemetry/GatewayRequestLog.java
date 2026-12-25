package com.example.ratelimiter.gateway.telemetry;

import java.time.Instant;

/**
 * Immutable record of one authenticated request that reached the inbound API
 * gateway ({@code /gateway/{targetId}/**}). Every field is derived from the
 * real servlet request/response, never synthesised.
 */
public record GatewayRequestLog(
        long sequence,
        Instant timestamp,
        String clientId,
        String applicationName,
        String source,
        Long targetId,
        String targetName,
        String method,
        String path,
        int status,
        long latencyMs,
        GatewayDecision decision,
        boolean anomaly,
        Double anomalyScore,
        String anomalyPrediction,
        String error,
        Integer effectiveLimit,
        Integer remainingQuota) {
}
