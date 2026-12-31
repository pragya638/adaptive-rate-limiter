package com.example.ratelimiter.gateway.adaptive;

import java.time.Instant;
import java.util.List;

/**
 * Read-only snapshot used by the gateway adaptive-limit audit endpoint.
 */
public record GatewayAdaptiveStatusDto(
        boolean enabled,
        String mode,
        double ewmaAlpha,
        long observationIntervalSeconds,
        long cooldownSeconds,
        int minLimit,
        int maxLimit,
        int initialLimit,
        List<TargetStatus> targets,
        List<GatewayAdaptiveDecision> recentDecisions) {

    public GatewayAdaptiveStatusDto {
        targets = targets == null ? List.of() : List.copyOf(targets);
        recentDecisions = recentDecisions == null ? List.of() : List.copyOf(recentDecisions);
    }

    public record TargetStatus(
            long targetId,
            int configuredLimit,
            int currentLimit,
            long pendingRequests,
            double currentRequestRatePerSecond,
            double ewmaRequestRatePerSecond,
            String trend,
            String lastDecision,
            int consecutiveNormalWindows,
            int consecutiveGrowthWindows,
            long version,
            Instant lastEvaluatedAt,
            Instant lastChangedAt,
            Instant lastDecisionAt,
            long lastWindowRequests,
            double windowErrorRate,
            double windowRejectionRate,
            boolean anomaly,
            Double anomalyScore,
            String anomalyPrediction,
            Instant lastAnomalyAt,
            String targetName) {
    }
}
