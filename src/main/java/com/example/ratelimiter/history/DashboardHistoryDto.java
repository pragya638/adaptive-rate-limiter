package com.example.ratelimiter.history;

import java.time.Instant;
import java.util.List;

/**
 * Read-only snapshot of retained dashboard history.
 *
 * <p>All lists are ordered oldest to newest. Only operational metrics and
 * decision explanations are exposed; service URLs, credentials, and other
 * configuration internals are not included.
 */
public record DashboardHistoryDto(
        Instant generatedAt,
        String storage,
        boolean survivesRestart,
        int maxRecords,
        List<TrafficRecord> traffic,
        List<AnomalyRecord> anomalies,
        List<DecisionRecord> decisions,
        List<LimitRecord> limits) {

    public record TrafficRecord(
            long windowSequence,
            Instant windowStart,
            Instant windowEnd,
            long requestCount,
            long allowedRequests,
            long rejectedRequests,
            double clientErrorRate,
            double requestRate,
            double ewmaRequestRate,
            double errorRate,
            double windowRejectedRate) {
        public TrafficRecord(long windowSequence, Instant windowStart, Instant windowEnd,
                long requestCount, long allowedRequests, long rejectedRequests,
                double clientErrorRate, double requestRate, double ewmaRequestRate, double errorRate) {
            this(windowSequence, windowStart, windowEnd, requestCount, allowedRequests, rejectedRequests,
                    clientErrorRate, requestRate, ewmaRequestRate, errorRate, 0.0);
        }
    }

    public record AnomalyRecord(
            long windowSequence,
            Instant evaluatedAt,
            boolean available,
            Boolean isAnomaly,
            Double anomalyScore,
            String prediction,
            String model,
            String modelVersion,
            Instant predictionTimestamp,
            String status,
            String unavailableReason,
            Double inputRequestRate,
            Double inputErrorRate,
            Double inputBurstRatio,
            Long inputRequestCount) {
        public AnomalyRecord(long windowSequence, Instant evaluatedAt, boolean available, Boolean isAnomaly,
                Double anomalyScore, String prediction, String model) {
            this(windowSequence, evaluatedAt, available, isAnomaly, anomalyScore, prediction, model,
                    null, null, available ? "AVAILABLE" : "UNAVAILABLE",
                    available ? null : "ML assessment unavailable", null, null, null, null);
        }
    }

    public record DecisionRecord(
            long windowSequence,
            Instant evaluatedAt,
            String action,
            int previousLimit,
            int proposedLimit,
            int appliedLimit,
            String reasonCode,
            String explanation,
            Double anomalyScore,
            Double currentRequestRate,
            Double ewmaRequestRate) {
        public DecisionRecord(long windowSequence, Instant evaluatedAt, String action,
                int previousLimit, int proposedLimit, int appliedLimit,
                String reasonCode, String explanation) {
            this(windowSequence, evaluatedAt, action, previousLimit, proposedLimit, appliedLimit,
                    reasonCode, explanation, null, null, null);
        }
    }

    public record LimitRecord(
            long windowSequence,
            Instant evaluatedAt,
            int previousLimit,
            int limit,
            String action) {
    }
}
