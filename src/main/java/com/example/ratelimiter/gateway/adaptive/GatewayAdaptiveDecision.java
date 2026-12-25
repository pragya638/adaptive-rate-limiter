package com.example.ratelimiter.gateway.adaptive;

import java.time.Instant;

/**
 * Audit record for a gateway adaptive limit adjustment.
 */
public record GatewayAdaptiveDecision(
        long targetId,
        int previousLimit,
        int newLimit,
        double currentRps,
        double ewmaRps,
        String trend,
        Instant timestamp,
        String reason) {
}
