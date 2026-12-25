package com.example.ratelimiter.gateway.telemetry;

import java.time.Instant;
import java.util.List;

/**
 * Aggregated, read-only view of real inbound gateway traffic.
 */
public record GatewayTelemetrySnapshot(
        long totalRequests,
        long allowedRequests,
        long rejectedRequests,
        long errorRequests,
        long anomalyEvents,
        double currentRequestsPerSecond,
        int bufferedLogSize,
        Instant startedAt,
        Instant generatedAt,
        List<SourceStat> sources,
        List<TargetStat> targets,
        List<EndpointStat> endpoints,
        List<GatewayAnomalyEvent> recentAnomalies) {

    public GatewayTelemetrySnapshot {
        sources = sources == null ? List.of() : List.copyOf(sources);
        targets = targets == null ? List.of() : List.copyOf(targets);
        endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
        recentAnomalies = recentAnomalies == null ? List.of() : List.copyOf(recentAnomalies);
    }

    public record SourceStat(
            String clientId,
            String applicationName,
            String source,
            long requests,
            long allowed,
            long rejected,
            long errors,
            double share) {
    }

    public record TargetStat(
            long targetId,
            String targetName,
            long requests,
            long allowed,
            long rejected,
            long errors) {
    }

    public record EndpointStat(
            String method,
            String path,
            long requests,
            long rejected) {
    }
}
