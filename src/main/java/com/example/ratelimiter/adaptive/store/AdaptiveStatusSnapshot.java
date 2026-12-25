package com.example.ratelimiter.adaptive.store;

import java.time.Instant;

/**
 * Redis-shared adaptive decision/status metadata. This is observational state;
 * the authoritative limit/counters remain in {@link AdaptiveLimitStore}.
 */
public record AdaptiveStatusSnapshot(
        int schemaVersion,
        Instant publishedAt,
        String evaluatorInstanceId,
        long leaderFence,
        long windowSequence,
        Instant lastEvaluationAt,
        Instant lastAdaptationAt,
        int currentLimit,
        DecisionSnapshot lastDecision,
        AnomalySnapshot latestAnomaly,
        TrafficSnapshot latestTraffic,
        FeatureVectorSnapshot latestFeatureVector) {

    public static final int SCHEMA_VERSION = 1;

    public record DecisionSnapshot(
            String action,
            int previousLimit,
            int appliedLimit,
            String reasonCode,
            String explanation,
            Instant evaluatedAt) {
    }

    public record AnomalySnapshot(
            boolean available,
            Boolean isAnomaly,
            Double anomalyScore,
            String prediction,
            String model,
            String modelVersion,
            String predictionTimestamp,
            String status,
            String unavailableReason) {
        public AnomalySnapshot(boolean available, Boolean isAnomaly, Double anomalyScore, String prediction,
                String model) {
            this(available, isAnomaly, anomalyScore, prediction, model, null, null,
                    available ? "AVAILABLE" : "UNAVAILABLE", available ? null : "ML assessment unavailable");
        }
    }

    public record FeatureVectorSnapshot(
            double requestRate,
            double errorRate,
            double burstRatio,
            long requestCount) {
    }

    public record TrafficSnapshot(
            long sequence,
            Instant start,
            Instant end,
            double durationSeconds,
            long requestCount,
            long allowedRequests,
            long rejectedRequests,
            double clientErrorRate,
            double requestRate,
            double ewmaRequestRate) {
    }
}
