package com.example.ratelimiter.history;

import java.time.Instant;

import com.example.ratelimiter.history.DashboardHistoryDto.AnomalyRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.DecisionRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.LimitRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.TrafficRecord;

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

/**
 * One dashboard observation. A single table holds all four series; only the
 * columns relevant to {@link #kind} are populated.
 */
@Entity
@Table(name = "dashboard_history_entries",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_dashboard_history_kind_sequence",
                columnNames = {"entry_kind", "window_sequence"}),
        indexes = @Index(
                name = "idx_dashboard_history_kind_sequence",
                columnList = "entry_kind,window_sequence"))
public class DashboardHistoryEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_kind", nullable = false, length = 16)
    private DashboardHistoryKind kind;

    @Column(name = "window_sequence", nullable = false)
    private long windowSequence;

    @Column(name = "window_start")
    private Instant windowStart;

    @Column(name = "window_end")
    private Instant windowEnd;

    @Column(name = "request_count")
    private Long requestCount;

    @Column(name = "allowed_requests")
    private Long allowedRequests;

    @Column(name = "rejected_requests")
    private Long rejectedRequests;

    @Column(name = "client_error_rate")
    private Double clientErrorRate;

    @Column(name = "request_rate")
    private Double requestRate;

    @Column(name = "ewma_request_rate")
    private Double ewmaRequestRate;

    @Column(name = "error_rate")
    private Double errorRate;

    @Column(name = "evaluated_at")
    private Instant evaluatedAt;

    @Column(name = "available")
    private Boolean available;

    @Column(name = "is_anomaly")
    private Boolean isAnomaly;

    @Column(name = "anomaly_score")
    private Double anomalyScore;

    @Column(length = 64)
    private String prediction;

    @Column(length = 128)
    private String model;

    @Column(name = "model_version", length = 256)
    private String modelVersion;

    @Column(name = "prediction_timestamp")
    private Instant predictionTimestamp;

    @Column(name = "anomaly_status", length = 32)
    private String anomalyStatus;

    @Column(name = "unavailable_reason", length = 500)
    private String unavailableReason;

    @Column(name = "input_request_rate")
    private Double inputRequestRate;

    @Column(name = "input_error_rate")
    private Double inputErrorRate;

    @Column(name = "input_burst_ratio")
    private Double inputBurstRatio;

    @Column(name = "input_request_count")
    private Long inputRequestCount;

    @Column(length = 32)
    private String action;

    @Column(name = "previous_limit")
    private Integer previousLimit;

    @Column(name = "proposed_limit")
    private Integer proposedLimit;

    @Column(name = "applied_limit")
    private Integer appliedLimit;

    @Column(name = "reason_code", length = 64)
    private String reasonCode;

    @Column(length = 1000)
    private String explanation;

    protected DashboardHistoryEntryEntity() {
    }

    public static DashboardHistoryEntryEntity traffic(TrafficRecord record) {
        DashboardHistoryEntryEntity entry = new DashboardHistoryEntryEntity();
        entry.kind = DashboardHistoryKind.TRAFFIC;
        entry.windowSequence = record.windowSequence();
        entry.windowStart = record.windowStart();
        entry.windowEnd = record.windowEnd();
        entry.requestCount = record.requestCount();
        entry.allowedRequests = record.allowedRequests();
        entry.rejectedRequests = record.rejectedRequests();
        entry.clientErrorRate = record.clientErrorRate();
        entry.requestRate = record.requestRate();
        entry.ewmaRequestRate = record.ewmaRequestRate();
        entry.errorRate = record.errorRate();
        return entry;
    }

    public static DashboardHistoryEntryEntity anomaly(AnomalyRecord record) {
        DashboardHistoryEntryEntity entry = new DashboardHistoryEntryEntity();
        entry.kind = DashboardHistoryKind.ANOMALY;
        entry.windowSequence = record.windowSequence();
        entry.evaluatedAt = record.evaluatedAt();
        entry.available = record.available();
        entry.isAnomaly = record.isAnomaly();
        entry.anomalyScore = record.anomalyScore();
        entry.prediction = record.prediction();
        entry.model = record.model();
        entry.modelVersion = record.modelVersion();
        entry.predictionTimestamp = record.predictionTimestamp();
        entry.anomalyStatus = record.status();
        entry.unavailableReason = record.unavailableReason();
        entry.inputRequestRate = record.inputRequestRate();
        entry.inputErrorRate = record.inputErrorRate();
        entry.inputBurstRatio = record.inputBurstRatio();
        entry.inputRequestCount = record.inputRequestCount();
        return entry;
    }

    public static DashboardHistoryEntryEntity decision(DecisionRecord record) {
        DashboardHistoryEntryEntity entry = new DashboardHistoryEntryEntity();
        entry.kind = DashboardHistoryKind.DECISION;
        entry.windowSequence = record.windowSequence();
        entry.evaluatedAt = record.evaluatedAt();
        entry.action = record.action();
        entry.previousLimit = record.previousLimit();
        entry.proposedLimit = record.proposedLimit();
        entry.appliedLimit = record.appliedLimit();
        entry.reasonCode = record.reasonCode();
        entry.explanation = record.explanation();
        return entry;
    }

    public static DashboardHistoryEntryEntity limit(LimitRecord record) {
        DashboardHistoryEntryEntity entry = new DashboardHistoryEntryEntity();
        entry.kind = DashboardHistoryKind.LIMIT;
        entry.windowSequence = record.windowSequence();
        entry.evaluatedAt = record.evaluatedAt();
        entry.previousLimit = record.previousLimit();
        entry.appliedLimit = record.limit();
        entry.action = record.action();
        return entry;
    }

    public TrafficRecord toTraffic() {
        return new TrafficRecord(
                windowSequence,
                windowStart,
                windowEnd,
                value(requestCount),
                value(allowedRequests),
                value(rejectedRequests),
                value(clientErrorRate),
                value(requestRate),
                value(ewmaRequestRate),
                value(errorRate));
    }

    public AnomalyRecord toAnomaly() {
        return new AnomalyRecord(
                windowSequence,
                evaluatedAt,
                Boolean.TRUE.equals(available),
                isAnomaly,
                anomalyScore,
                prediction,
                model,
                modelVersion,
                predictionTimestamp,
                anomalyStatus == null ? (Boolean.TRUE.equals(available) ? "AVAILABLE" : "UNAVAILABLE") : anomalyStatus,
                unavailableReason,
                inputRequestRate,
                inputErrorRate,
                inputBurstRatio,
                inputRequestCount);
    }

    public DecisionRecord toDecision() {
        return new DecisionRecord(
                windowSequence,
                evaluatedAt,
                action,
                value(previousLimit),
                value(proposedLimit),
                value(appliedLimit),
                reasonCode,
                explanation);
    }

    public LimitRecord toLimit() {
        return new LimitRecord(
                windowSequence,
                evaluatedAt,
                value(previousLimit),
                value(appliedLimit),
                action);
    }

    private static long value(Long value) {
        return value == null ? 0L : value;
    }

    private static int value(Integer value) {
        return value == null ? 0 : value;
    }

    private static double value(Double value) {
        return value == null ? 0.0 : value;
    }

    public DashboardHistoryKind getKind() {
        return kind;
    }

    public long getWindowSequence() {
        return windowSequence;
    }
}
