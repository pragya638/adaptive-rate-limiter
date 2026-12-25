package com.example.ratelimiter.gateway.telemetry;

import java.time.Instant;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only telemetry for the inbound gateway. Public endpoints expose real
 * aggregate data with client identities redacted; detailed endpoints require
 * the management API key.
 */
@RestController
@RequestMapping("/api/gateway")
public class GatewayTelemetryController {

    private static final String REDACTED = "redacted";

    private final GatewayTelemetry telemetry;

    public GatewayTelemetryController(GatewayTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    @GetMapping("/telemetry")
    public PublicTelemetrySnapshot telemetry() {
        return PublicTelemetrySnapshot.from(telemetry.snapshot());
    }

    @GetMapping("/requests")
    public PublicRequestPage requests(
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "25") int size) {
        return PublicRequestPage.from(telemetry.page(page, size));
    }

    @GetMapping("/telemetry/detailed")
    public GatewayTelemetrySnapshot detailedTelemetry() {
        return telemetry.snapshot();
    }

    @GetMapping("/requests/detailed")
    public GatewayTelemetry.GatewayRequestPage detailedRequests(
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "25") int size) {
        return telemetry.page(page, size);
    }

    public record PublicTelemetrySnapshot(
            long totalRequests,
            long allowedRequests,
            long rejectedRequests,
            long errorRequests,
            long anomalyEvents,
            double currentRequestsPerSecond,
            int bufferedLogSize,
            Instant startedAt,
            Instant generatedAt,
            List<PublicSourceStat> sources,
            List<GatewayTelemetrySnapshot.TargetStat> targets,
            List<GatewayTelemetrySnapshot.EndpointStat> endpoints,
            List<GatewayAnomalyEvent> recentAnomalies) {

        public PublicTelemetrySnapshot {
            sources = sources == null ? List.of() : List.copyOf(sources);
            targets = targets == null ? List.of() : List.copyOf(targets);
            endpoints = endpoints == null ? List.of() : List.copyOf(endpoints);
            recentAnomalies = recentAnomalies == null ? List.of() : List.copyOf(recentAnomalies);
        }

        public static PublicTelemetrySnapshot from(GatewayTelemetrySnapshot snapshot) {
            List<PublicSourceStat> sources = snapshot.sources().stream()
                    .map(PublicSourceStat::from)
                    .toList();
            return new PublicTelemetrySnapshot(
                    snapshot.totalRequests(),
                    snapshot.allowedRequests(),
                    snapshot.rejectedRequests(),
                    snapshot.errorRequests(),
                    snapshot.anomalyEvents(),
                    snapshot.currentRequestsPerSecond(),
                    snapshot.bufferedLogSize(),
                    snapshot.startedAt(),
                    snapshot.generatedAt(),
                    sources,
                    snapshot.targets(),
                    snapshot.endpoints(),
                    snapshot.recentAnomalies());
        }
    }

    public record PublicSourceStat(
            String clientId,
            String applicationName,
            String source,
            long requests,
            long allowed,
            long rejected,
            long errors,
            double share) {

        public static PublicSourceStat from(GatewayTelemetrySnapshot.SourceStat stat) {
            return new PublicSourceStat(
                    REDACTED,
                    REDACTED,
                    stat.source(),
                    stat.requests(),
                    stat.allowed(),
                    stat.rejected(),
                    stat.errors(),
                    stat.share());
        }
    }

    public record PublicRequestPage(List<PublicRequestLog> items, int page, int size, long total) {
        public PublicRequestPage {
            items = items == null ? List.of() : List.copyOf(items);
        }

        public static PublicRequestPage from(GatewayTelemetry.GatewayRequestPage page) {
            List<PublicRequestLog> items = page.items().stream()
                    .map(PublicRequestLog::from)
                    .toList();
            return new PublicRequestPage(items, page.page(), page.size(), page.total());
        }
    }

    public record PublicRequestLog(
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

        public static PublicRequestLog from(GatewayRequestLog log) {
            return new PublicRequestLog(
                    log.sequence(),
                    log.timestamp(),
                    REDACTED,
                    REDACTED,
                    log.source(),
                    log.targetId(),
                    log.targetName(),
                    log.method(),
                    log.path(),
                    log.status(),
                    log.latencyMs(),
                    log.decision(),
                    log.anomaly(),
                    log.anomalyScore(),
                    log.anomalyPrediction(),
                    log.error() == null || log.error().isBlank() ? null : "request failed",
                    log.effectiveLimit(),
                    log.remainingQuota());
        }
    }
}
