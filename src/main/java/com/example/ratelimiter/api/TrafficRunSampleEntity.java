package com.example.ratelimiter.api;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/** One persisted attempt within a traffic run. Bodies/credentials are never stored. */
@Entity
@Table(name = "traffic_run_samples",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_traffic_run_samples_index",
                columnNames = {"run_id", "sample_index"}),
        indexes = @Index(name = "idx_traffic_run_samples_run", columnList = "run_id,sample_index"))
public class TrafficRunSampleEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "run_id", nullable = false, length = 36)
    private String runId;
    @Column(name = "sample_index", nullable = false)
    private int sampleIndex;
    @Column(name = "attempted_at", nullable = false)
    private Instant attemptedAt;
    @Enumerated(EnumType.STRING)
    @Column(name = "traffic_source", length = 30)
    private TrafficSource trafficSource;
    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", length = 40)
    private TrafficRunOutcome outcome;
    @Column(nullable = false)
    private boolean allowed;
    @Column(nullable = false)
    private int status;
    @Column(name = "latency_ms", nullable = false)
    private long latencyMs;
    @Column(name = "upstream_rate_limited", nullable = false)
    private boolean upstreamRateLimited;
    @Column(name = "retry_after_seconds", nullable = false)
    private long retryAfterSeconds;
    @Column(name = "effective_limit", nullable = false)
    private int effectiveLimit;
    @Column(name = "ewma_request_rate")
    private Double ewmaRequestRate;
    @Column(name = "anomaly_score")
    private Double anomalyScore;
    @Column(name = "anomaly_label", length = 40)
    private String anomalyLabel;
    @Column(name = "decision_action", length = 40)
    private String decisionAction;
    @Column(name = "decision_reason", length = 1000)
    private String decisionReason;
    @Column(length = 1000)
    private String error;

    protected TrafficRunSampleEntity() { }

    public TrafficRunSampleEntity(String runId, TrafficRunSampleDto sample) {
        this.runId = runId;
        this.sampleIndex = sample.index();
        this.attemptedAt = sample.attemptedAt();
        this.trafficSource = sample.source();
        this.outcome = sample.outcome();
        this.allowed = sample.allowed();
        this.status = sample.status();
        this.latencyMs = sample.latencyMs();
        this.upstreamRateLimited = sample.upstreamRateLimited();
        this.retryAfterSeconds = sample.retryAfterSeconds();
        this.effectiveLimit = sample.effectiveLimit();
        this.ewmaRequestRate = sample.ewmaRequestRate();
        this.anomalyScore = sample.anomalyScore();
        this.anomalyLabel = sample.anomalyLabel();
        this.decisionAction = sample.decisionAction();
        this.decisionReason = sample.decisionReason();
        this.error = sample.error() == null || sample.error().length() <= 1000 ? sample.error() : sample.error().substring(0, 1000);
    }

    public TrafficRunSampleDto toDto() {
        TrafficRunOutcome resolvedOutcome = outcome;
        if (resolvedOutcome == null) {
            if (!allowed) resolvedOutcome = TrafficRunOutcome.GATEWAY_RATE_LIMITED;
            else if (upstreamRateLimited) resolvedOutcome = TrafficRunOutcome.UPSTREAM_RATE_LIMITED;
            else if (status >= 500) resolvedOutcome = TrafficRunOutcome.UPSTREAM_SERVER_ERROR;
            else if (status >= 400) resolvedOutcome = TrafficRunOutcome.UPSTREAM_CLIENT_ERROR;
            else resolvedOutcome = TrafficRunOutcome.UPSTREAM_SUCCESS;
        }
        TrafficSource resolvedSource = trafficSource == null ? TrafficSource.PROFILE_SIMULATION : trafficSource;
        return new TrafficRunSampleDto(sampleIndex, attemptedAt, resolvedSource, resolvedOutcome, allowed, status, latencyMs,
                upstreamRateLimited, retryAfterSeconds, effectiveLimit, ewmaRequestRate,
                anomalyScore, anomalyLabel, decisionAction, decisionReason, error);
    }

    public String getRunId() { return runId; }
}
