package com.example.ratelimiter.gateway.adaptive;

import java.time.Instant;

/**
 * Audit record for a gateway adaptive limit adjustment.
 */
public record GatewayAdaptiveDecision(
        long targetId,
        int previousLimit,
        int newLimit,
        String decision,
        double currentRps,
        double ewmaRps,
        Double anomalyScore,
        String anomalyPrediction,
        double errorRate,
        double rejectionRate,
        String trend,
        Instant timestamp,
        String reason) {
}
