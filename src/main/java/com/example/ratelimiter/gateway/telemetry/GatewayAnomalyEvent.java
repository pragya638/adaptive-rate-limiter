package com.example.ratelimiter.gateway.telemetry;

import java.time.Instant;

/**
 * One Isolation Forest inference result produced for a target's observation
 * window. These events are emitted only when the Python ML service actually
 * returned a prediction; unavailable results are not recorded as anomalies.
 */
public record GatewayAnomalyEvent(
        long sequence,
        Instant timestamp,
        long targetId,
        double anomalyScore,
        String prediction,
        double currentRps,
        double errorRate,
        String action) {
}
