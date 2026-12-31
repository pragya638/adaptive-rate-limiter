package com.example.ratelimiter.gateway.adaptive;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/**
 * Persisted record of one gateway adaptive controller decision.
 */
@Entity
@Table(name = "gateway_decision_log",
        indexes = {
                @Index(name = "idx_gateway_decision_target_time", columnList = "target_id,decided_at"),
                @Index(name = "idx_gateway_decision_time", columnList = "decided_at")
        })
public class GatewayDecisionLogEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "decided_at", nullable = false)
    private Instant decidedAt;

    @Column(name = "target_id", nullable = false)
    private long targetId;

    @Column(name = "target_name", length = 200)
    private String targetName;

    @Column(name = "previous_limit", nullable = false)
    private int previousLimit;

    @Column(name = "new_limit", nullable = false)
    private int newLimit;

    @Column(name = "decision", nullable = false, length = 32)
    private String decision;

    @Column(length = 1000)
    private String reason;

    @Column(name = "ml_score")
    private Double mlScore;

    @Column(length = 32)
    private String prediction;

    @Column(name = "ewma_rps", nullable = false)
    private double ewmaRps;

    @Column(name = "current_rps", nullable = false)
    private double currentRps;

    @Column(name = "error_rate", nullable = false)
    private double errorRate;

    @Column(name = "rejection_rate", nullable = false)
    private double rejectionRate;

    protected GatewayDecisionLogEntity() {
    }

    public static GatewayDecisionLogEntity from(GatewayDecisionLogEntry entry, String targetName) {
        GatewayDecisionLogEntity entity = new GatewayDecisionLogEntity();
        entity.decidedAt = entry.timestamp();
        entity.targetId = entry.targetId();
        entity.targetName = targetName;
        entity.previousLimit = entry.previousLimit();
        entity.newLimit = entry.newLimit();
        entity.decision = entry.decision();
        entity.reason = entry.reason();
        entity.mlScore = entry.mlScore();
        entity.prediction = entry.prediction();
        entity.ewmaRps = entry.ewmaRps();
        entity.currentRps = entry.currentRps();
        entity.errorRate = entry.errorRate();
        entity.rejectionRate = entry.rejectionRate();
        return entity;
    }

    public GatewayDecisionLogEntry toEntry() {
        return new GatewayDecisionLogEntry(
                id == null ? 0L : id,
                decidedAt,
                targetId,
                targetName,
                previousLimit,
                newLimit,
                decision,
                reason,
                mlScore,
                prediction,
                ewmaRps,
                currentRps,
                errorRate,
                rejectionRate);
    }

    public Long getId() {
        return id;
    }
}
