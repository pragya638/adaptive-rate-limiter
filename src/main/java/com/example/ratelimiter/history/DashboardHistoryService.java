package com.example.ratelimiter.history;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;

import com.example.ratelimiter.adaptive.AdaptiveDecision;
import com.example.ratelimiter.adaptive.AnomalyAssessment;
import com.example.ratelimiter.history.DashboardHistoryDto.AnomalyRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.DecisionRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.LimitRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.TrafficRecord;
import com.example.ratelimiter.monitoring.TrafficMetricsDto;

/**
 * Records completed windows and adaptive evaluations and exposes bounded,
 * read-only snapshots to the dashboard.
 */
@Service
public class DashboardHistoryService {

    private final DashboardHistoryStore store;
    private final DashboardHistoryProperties properties;
    private final Clock clock;

    public DashboardHistoryService(DashboardHistoryStore store, DashboardHistoryProperties properties, Clock clock) {
        this.store = store;
        this.properties = properties;
        this.clock = clock;
    }

    public void recordTrafficWindow(TrafficMetricsDto window) {
        if (window == null) {
            throw new IllegalArgumentException("window cannot be null");
        }
        store.recordTraffic(new TrafficRecord(
                window.getWindowSequence(),
                window.getWindowStart(),
                window.getWindowEnd(),
                window.getWindowRequestCount(),
                window.getWindowAllowedRequests(),
                window.getWindowRejectedRequests(),
                window.getClientErrorRate(),
                window.getCurrentRequestRate(),
                window.getEwmaRequestRate(),
                window.getErrorRate(),
                window.getWindowRejectedRate()));
    }

    public void recordEvaluation(TrafficMetricsDto window, AnomalyAssessment anomaly,
            AdaptiveDecision decision, int appliedLimit) {
        recordEvaluation(window, anomaly, decision, appliedLimit, null);
    }

    public void recordEvaluation(TrafficMetricsDto window, AnomalyAssessment anomaly,
            AdaptiveDecision decision, int appliedLimit, com.example.ratelimiter.adaptive.client.TrafficFeaturesRequest features) {
        if (window == null || anomaly == null || decision == null) {
            throw new IllegalArgumentException("evaluation history inputs cannot be null");
        }
        Instant evaluatedAt = decision.getEvaluatedAt();
        String action = decision.getAction() == null ? null : decision.getAction().name();

        store.recordEvaluation(
                toAnomalyRecord(window, anomaly, evaluatedAt, features),
                new DecisionRecord(
                        window.getWindowSequence(),
                        evaluatedAt,
                        action,
                        decision.getCurrentLimit(),
                        decision.getProposedLimit(),
                        appliedLimit,
                        decision.getReasonCode(),
                        decision.getExplanation(),
                        anomaly.getAnomalyScore(),
                        window.getCurrentRequestRate(),
                        window.getEwmaRequestRate()),
                new LimitRecord(
                        window.getWindowSequence(),
                        evaluatedAt,
                        decision.getCurrentLimit(),
                        appliedLimit,
                        action));
    }

    public void recordAnomalyAssessment(TrafficMetricsDto window, AnomalyAssessment anomaly,
            com.example.ratelimiter.adaptive.client.TrafficFeaturesRequest features, Instant evaluatedAt,
            String unavailableReason) {
        if (window == null || anomaly == null) {
            throw new IllegalArgumentException("anomaly history inputs cannot be null");
        }
        Instant at = evaluatedAt == null ? clock.instant() : evaluatedAt;
        AnomalyRecord record = toAnomalyRecord(window, anomaly, at, features);
        if (!anomaly.isAvailable()) {
            record = new AnomalyRecord(record.windowSequence(), record.evaluatedAt(), false, null,
                    null, null, null, null, null, "UNAVAILABLE",
                    unavailableReason == null ? "ML assessment unavailable" : unavailableReason,
                    record.inputRequestRate(), record.inputErrorRate(), record.inputBurstRatio(), record.inputRequestCount());
        }
        store.recordAnomaly(record);
    }

    private AnomalyRecord toAnomalyRecord(TrafficMetricsDto window, AnomalyAssessment anomaly, Instant evaluatedAt,
            com.example.ratelimiter.adaptive.client.TrafficFeaturesRequest features) {
        Instant predictionTs = parseInstant(anomaly.getPredictionTimestamp());
        return new AnomalyRecord(
                window.getWindowSequence(),
                evaluatedAt,
                anomaly.isAvailable(),
                anomaly.getIsAnomaly(),
                anomaly.getAnomalyScore(),
                anomaly.getPrediction(),
                anomaly.getModel(),
                anomaly.getModelVersion(),
                predictionTs,
                anomaly.isAvailable() ? "AVAILABLE" : "UNAVAILABLE",
                anomaly.isAvailable() ? null : "ML assessment unavailable",
                features == null ? null : features.getRequestRate(),
                features == null ? null : features.getErrorRate(),
                features == null ? null : features.getBurstRatio(),
                features == null ? null : features.getRequestCount());
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    public DashboardHistoryDto snapshot() {
        DashboardHistoryStore.Snapshot snapshot = store.snapshot();
        return new DashboardHistoryDto(
                clock.instant(),
                store.storage(),
                store.survivesRestart(),
                properties.getMaxRecords(),
                snapshot.traffic(),
                snapshot.anomalies(),
                snapshot.decisions(),
                snapshot.limits());
    }
}
