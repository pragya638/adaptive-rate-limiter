package com.example.ratelimiter.gateway.telemetry;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.example.ratelimiter.gateway.adaptive.GatewayAnomalySnapshot;

/**
 * In-process, bounded telemetry store for the inbound gateway.
 */
@Component
public class GatewayTelemetry {

    private static final int MAX_LOGS = 2_000;
    private static final int MAX_ANOMALIES = 200;
    private static final long RATE_WINDOW_MILLIS = 10_000L;

    private final Clock clock;
    private final Instant startedAt;
    private final Deque<GatewayRequestLog> logs = new ArrayDeque<>();
    private final Deque<GatewayAnomalyEvent> anomalies = new ArrayDeque<>();

    private long sequence;
    private long anomalySequence;
    private long totalRequests;
    private long allowedRequests;
    private long rejectedRequests;
    private long errorRequests;

    public GatewayTelemetry(Clock clock) {
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    public synchronized void record(String clientId, String applicationName, String source, Long targetId, String targetName,
            String method, String path, int status, long latencyMs, GatewayDecision decision,
            GatewayAnomalySnapshot anomaly, String error) {
        record(clientId, applicationName, source, targetId, targetName, method, path, status, latencyMs, decision, anomaly,
                error, null, null);
    }

    public synchronized void record(String clientId, String applicationName, String source, Long targetId, String targetName,
            String method, String path, int status, long latencyMs, GatewayDecision decision,
            GatewayAnomalySnapshot anomaly, String error, Integer effectiveLimit, Integer remainingQuota) {
        boolean anomalous = anomaly != null && anomaly.available() && anomaly.anomaly();
        Double anomalyScore = anomaly == null || !anomaly.available() ? null : anomaly.anomalyScore();
        String anomalyPrediction = anomaly == null || !anomaly.available() ? null : anomaly.prediction();

        GatewayRequestLog log = new GatewayRequestLog(
                ++sequence,
                clock.instant(),
                clientId == null || clientId.isBlank() ? "unknown" : clientId,
                applicationName == null || applicationName.isBlank() ? "Unregistered Client" : applicationName,
                source == null || source.isBlank() ? "LIVE_EXTERNAL_CLIENT" : source,
                targetId,
                targetName,
                method,
                path,
                status,
                Math.max(0L, latencyMs),
                decision,
                anomalous,
                anomalyScore,
                anomalyPrediction,
                error,
                effectiveLimit,
                remainingQuota);

        logs.addFirst(log);
        while (logs.size() > MAX_LOGS) {
            logs.removeLast();
        }

        totalRequests++;
        switch (decision) {
            case ALLOWED -> allowedRequests++;
            case REJECTED -> rejectedRequests++;
            case ERROR -> errorRequests++;
        }
    }

    public synchronized void recordAnomaly(long targetId, double anomalyScore, String prediction,
            double currentRps, double errorRate, String action) {
        GatewayAnomalyEvent event = new GatewayAnomalyEvent(
                ++anomalySequence,
                clock.instant(),
                targetId,
                anomalyScore,
                prediction,
                currentRps,
                errorRate,
                action);
        anomalies.addFirst(event);
        while (anomalies.size() > MAX_ANOMALIES) {
            anomalies.removeLast();
        }
    }

    public synchronized GatewayTelemetrySnapshot snapshot() {
        long now = clock.millis();
        long cutoff = now - RATE_WINDOW_MILLIS;
        int recent = 0;
        for (GatewayRequestLog log : logs) {
            if (log.timestamp().toEpochMilli() >= cutoff) {
                recent++;
            } else {
                break;
            }
        }
        double rps = recent / (RATE_WINDOW_MILLIS / 1000.0);

        Map<String, SourceAccumulator> sources = new LinkedHashMap<>();
        Map<Long, TargetAccumulator> targets = new LinkedHashMap<>();
        Map<String, EndpointAccumulator> endpoints = new LinkedHashMap<>();
        long bufferCount = logs.size();

        for (GatewayRequestLog log : logs) {
            String sourceKey = log.clientId() + "|" + log.source();
            SourceAccumulator src = sources.computeIfAbsent(sourceKey,
                    key -> new SourceAccumulator(log.clientId(), log.applicationName(), log.source()));
            if ((src.applicationName == null || src.applicationName.isBlank()) && log.applicationName() != null) {
                src.applicationName = log.applicationName();
            }
            src.requests++;
            switch (log.decision()) {
                case ALLOWED -> src.allowed++;
                case REJECTED -> src.rejected++;
                case ERROR -> src.errors++;
            }

            if (log.targetId() != null) {
                TargetAccumulator target = targets.computeIfAbsent(log.targetId(),
                        key -> new TargetAccumulator(log.targetId(), log.targetName()));
                if (target.targetName == null && log.targetName() != null) {
                    target.targetName = log.targetName();
                }
                target.requests++;
                switch (log.decision()) {
                    case ALLOWED -> target.allowed++;
                    case REJECTED -> target.rejected++;
                    case ERROR -> target.errors++;
                }
            }

            String endpointKey = log.method() + " " + log.path();
            EndpointAccumulator endpoint = endpoints.computeIfAbsent(endpointKey,
                    key -> new EndpointAccumulator(log.method(), log.path()));
            endpoint.requests++;
            if (log.decision() == GatewayDecision.REJECTED) {
                endpoint.rejected++;
            }
        }

        List<GatewayTelemetrySnapshot.SourceStat> sourceStats = new ArrayList<>();
        for (SourceAccumulator src : sources.values()) {
            double share = bufferCount == 0 ? 0.0 : src.requests / (double) bufferCount;
            sourceStats.add(new GatewayTelemetrySnapshot.SourceStat(src.clientId, src.applicationName, src.source,
                    src.requests, src.allowed, src.rejected, src.errors, round(share)));
        }
        sourceStats.sort(Comparator.comparingLong(GatewayTelemetrySnapshot.SourceStat::requests).reversed());

        List<GatewayTelemetrySnapshot.TargetStat> targetStats = new ArrayList<>();
        for (TargetAccumulator target : targets.values()) {
            targetStats.add(new GatewayTelemetrySnapshot.TargetStat(target.targetId, target.targetName,
                    target.requests, target.allowed, target.rejected, target.errors));
        }
        targetStats.sort(Comparator.comparingLong(GatewayTelemetrySnapshot.TargetStat::requests).reversed());

        List<GatewayTelemetrySnapshot.EndpointStat> endpointStats = new ArrayList<>();
        for (EndpointAccumulator endpoint : endpoints.values()) {
            endpointStats.add(new GatewayTelemetrySnapshot.EndpointStat(endpoint.method, endpoint.path,
                    endpoint.requests, endpoint.rejected));
        }
        endpointStats.sort(Comparator.comparingLong(GatewayTelemetrySnapshot.EndpointStat::requests).reversed());

        List<GatewayAnomalyEvent> recentAnomalies = new ArrayList<>(anomalies);

        return new GatewayTelemetrySnapshot(
                totalRequests,
                allowedRequests,
                rejectedRequests,
                errorRequests,
                anomalySequence,
                round(rps),
                logs.size(),
                startedAt,
                clock.instant(),
                sourceStats,
                targetStats,
                endpointStats,
                recentAnomalies);
    }

    public synchronized GatewayRequestPage page(int page, int size) {
        int safeSize = Math.max(1, Math.min(size, 200));
        int safePage = Math.max(0, page);
        long total = logs.size();
        int from = Math.min(safePage * safeSize, logs.size());
        int to = Math.min(from + safeSize, logs.size());
        List<GatewayRequestLog> items = new ArrayList<>(to - from);
        int index = 0;
        for (GatewayRequestLog log : logs) {
            if (index >= from && index < to) {
                items.add(log);
            }
            index++;
            if (index >= to) {
                break;
            }
        }
        return new GatewayRequestPage(items, safePage, safeSize, total);
    }

    private static double round(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return 0.0;
        }
        return Math.round(value * 1000.0) / 1000.0;
    }

    public record GatewayRequestPage(List<GatewayRequestLog> items, int page, int size, long total) {
        public GatewayRequestPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    private static final class SourceAccumulator {
        private final String clientId;
        private String applicationName;
        private final String source;
        private long requests;
        private long allowed;
        private long rejected;
        private long errors;

        private SourceAccumulator(String clientId, String applicationName, String source) {
            this.clientId = clientId;
            this.applicationName = applicationName;
            this.source = source;
        }
    }

    private static final class TargetAccumulator {
        private final long targetId;
        private String targetName;
        private long requests;
        private long allowed;
        private long rejected;
        private long errors;

        private TargetAccumulator(long targetId, String targetName) {
            this.targetId = targetId;
            this.targetName = targetName;
        }
    }

    private static final class EndpointAccumulator {
        private final String method;
        private final String path;
        private long requests;
        private long rejected;

        private EndpointAccumulator(String method, String path) {
            this.method = method;
            this.path = path;
        }
    }
}
