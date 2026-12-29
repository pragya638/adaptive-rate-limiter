package com.example.ratelimiter.gateway.adaptive;

import java.time.Instant;

/**
 * Durable audit record for one gateway adaptive decision.
 */
public record GatewayDecisionLogEntry(
        long id,
        Instant timestamp,
        long targetId,
        String targetName,
        int previousLimit,
        int newLimit,
        String decision,
        String reason,
        Double mlScore,
        String prediction,
        double ewmaRps,
        double currentRps,
        double errorRate,
        double rejectionRate) {
}
