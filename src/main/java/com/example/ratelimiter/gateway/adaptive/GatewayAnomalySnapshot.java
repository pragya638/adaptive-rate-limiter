package com.example.ratelimiter.gateway.adaptive;

import java.time.Instant;

/**
 * Latest Isolation Forest assessment observed for a single target. A snapshot
 * with {@code available == false} means no ML prediction has been recorded yet
 * (for example the ML service was unreachable).
 */
public record GatewayAnomalySnapshot(
        boolean available,
        boolean anomaly,
        Double anomalyScore,
        String prediction,
        Instant evaluatedAt) {

    public static GatewayAnomalySnapshot unavailable() {
        return new GatewayAnomalySnapshot(false, false, null, null, null);
    }
}
