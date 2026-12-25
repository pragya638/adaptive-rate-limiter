package com.example.ratelimiter.api;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

@Entity
@Table(name = "traffic_runs", indexes = {
        @Index(name = "idx_traffic_runs_target_started", columnList = "target_id,started_at")
})
public class TrafficRunEntity {

    @Id
    @Column(length = 36)
    private String id;
    @Column(name = "target_id", nullable = false)
    private Long targetId;
    @Column(name = "target_name", nullable = false, length = 200)
    private String targetName;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TrafficRunStatus status;
    @Enumerated(EnumType.STRING)
    @Column(name = "run_mode", length = 20)
    private TrafficRunMode mode;
    @Enumerated(EnumType.STRING)
    @Column(length = 30)
    private TrafficPattern pattern;
    @Enumerated(EnumType.STRING)
    @Column(name = "traffic_source", length = 30)
    private TrafficSource trafficSource;
    @Column(name = "started_at", nullable = false)
    private Instant startedAt;
    @Column(name = "finished_at")
    private Instant finishedAt;
    @Column(name = "request_count", nullable = false)
    private int requestCount;
    @Column(name = "interval_millis", nullable = false)
    private int intervalMillis;
    @Column(nullable = false)
    private int concurrency;
    @Column(name = "duration_seconds", nullable = false)
    private int durationSeconds;
    @Column(name = "requests_per_second")
    private Integer requestsPerSecond;
    @Column(name = "completed_requests", nullable = false)
    private int completedRequests;
    @Column(name = "allowed_requests", nullable = false)
    private int allowedRequests;
    @Column(name = "rejected_requests", nullable = false)
    private int rejectedRequests;
    @Column(name = "successful_requests", nullable = false)
    private int successfulRequests;
    @Column(name = "failed_requests", nullable = false)
    private int failedRequests;
    @Column(name = "upstream_rate_limited", nullable = false)
    private int upstreamRateLimited;
    @Column(name = "total_latency_ms", nullable = false)
    private long totalLatencyMs;
    @Column(name = "current_limit", nullable = false)
    private int currentLimit;
    @Column(name = "baseline_limit")
    private Integer baselineLimit;
    @Column(name = "latest_ewma")
    private Double latestEwma;
    @Column(name = "latest_anomaly_score")
    private Double latestAnomalyScore;
    @Column(name = "latest_anomaly_label", length = 40)
    private String latestAnomalyLabel;
    @Column(name = "latest_decision", length = 40)
    private String latestDecision;
    @Column(name = "latest_reason", length = 1000)
    private String latestReason;
    @Column(length = 1000)
    private String error;

    protected TrafficRunEntity() { }

    public TrafficRunEntity(String id, Long targetId, String targetName, TrafficRunMode mode,
            TrafficPattern pattern, TrafficSource trafficSource, int requestCount, int intervalMillis, int concurrency,
            int durationSeconds, Integer requestsPerSecond, int currentLimit, Integer baselineLimit,
            Instant startedAt) {
        this.id = id;
        this.targetId = targetId;
        this.targetName = targetName;
        this.status = TrafficRunStatus.RUNNING;
        this.mode = mode == null ? TrafficRunMode.STATIC : mode;
        this.pattern = pattern == null ? TrafficPattern.NORMAL : pattern;
        this.trafficSource = trafficSource == null ? TrafficSource.PROFILE_SIMULATION : trafficSource;
        this.requestCount = requestCount;
        this.intervalMillis = intervalMillis;
        this.concurrency = concurrency;
        this.durationSeconds = durationSeconds;
        this.requestsPerSecond = requestsPerSecond;
        this.currentLimit = currentLimit;
        this.baselineLimit = baselineLimit;
        this.startedAt = startedAt;
    }

    public synchronized void record(TrafficRunSampleDto sample, boolean successful) {
        completedRequests++;
        currentLimit = sample.effectiveLimit() > 0 ? sample.effectiveLimit() : currentLimit;
        if (sample.ewmaRequestRate() != null) latestEwma = sample.ewmaRequestRate();
        if (sample.anomalyScore() != null) latestAnomalyScore = sample.anomalyScore();
        if (sample.anomalyLabel() != null) latestAnomalyLabel = sample.anomalyLabel();
        if (sample.decisionAction() != null) latestDecision = sample.decisionAction();
        if (sample.decisionReason() != null) latestReason = sample.decisionReason();
        if (sample.allowed()) {
            allowedRequests++;
            totalLatencyMs += sample.latencyMs();
            if (successful) successfulRequests++; else failedRequests++;
            if (sample.upstreamRateLimited()) upstreamRateLimited++;
        } else {
            rejectedRequests++;
        }
    }

    public void complete(Instant finishedAt) { this.status = TrafficRunStatus.COMPLETED; this.finishedAt = finishedAt; }
    public void fail(Instant finishedAt, String error) { this.status = TrafficRunStatus.FAILED; this.finishedAt = finishedAt; this.error = truncate(error); }
    public void cancel(Instant finishedAt, String reason) { this.status = TrafficRunStatus.CANCELLED; this.finishedAt = finishedAt; this.error = truncate(reason); }
    private static String truncate(String value) { return value == null || value.length() <= 1000 ? value : value.substring(0, 1000); }

    public String getId() { return id; }
    public Long getTargetId() { return targetId; }
    public String getTargetName() { return targetName; }
    public TrafficRunStatus getStatus() { return status; }
    public TrafficRunMode getMode() { return mode == null ? TrafficRunMode.STATIC : mode; }
    public TrafficPattern getPattern() { return pattern == null ? TrafficPattern.NORMAL : pattern; }
    public TrafficSource getTrafficSource() { return trafficSource == null ? TrafficSource.PROFILE_SIMULATION : trafficSource; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public int getRequestCount() { return requestCount; }
    public int getIntervalMillis() { return intervalMillis; }
    public int getConcurrency() { return concurrency <= 0 ? 1 : concurrency; }
    public int getDurationSeconds() { return durationSeconds; }
    public Integer getRequestsPerSecond() { return requestsPerSecond; }
    public int getCompletedRequests() { return completedRequests; }
    public int getAllowedRequests() { return allowedRequests; }
    public int getRejectedRequests() { return rejectedRequests; }
    public int getSuccessfulRequests() { return successfulRequests; }
    public int getFailedRequests() { return failedRequests; }
    public int getUpstreamRateLimited() { return upstreamRateLimited; }
    public long getTotalLatencyMs() { return totalLatencyMs; }
    public int getCurrentLimit() { return currentLimit; }
    public Integer getBaselineLimit() { return baselineLimit; }
    public Double getLatestEwma() { return latestEwma; }
    public Double getLatestAnomalyScore() { return latestAnomalyScore; }
    public String getLatestAnomalyLabel() { return latestAnomalyLabel; }
    public String getLatestDecision() { return latestDecision; }
    public String getLatestReason() { return latestReason; }
    public String getError() { return error; }
}
