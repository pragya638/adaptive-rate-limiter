package com.example.ratelimiter.adaptive.integration;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.adaptive.AnomalyAssessment;
import com.example.ratelimiter.adaptive.AnomalyAssessmentProvider;
import com.example.ratelimiter.adaptive.MlOnlyAnomalyStatusHolder;
import com.example.ratelimiter.adaptive.TrafficAssessment;
import com.example.ratelimiter.adaptive.client.TrafficFeaturesRequest;
import com.example.ratelimiter.adaptive.mapping.MetricsToFeaturesMapper;
import com.example.ratelimiter.history.DashboardHistoryService;
import com.example.ratelimiter.monitoring.CompletedWindowListener;
import com.example.ratelimiter.monitoring.CompletedWindowStore;
import com.example.ratelimiter.monitoring.TrafficMetricsDto;

/**
 * Phase 3 ML-only path: consumes completed traffic windows, maps real window
 * metrics to ML features, calls the anomaly detector, and exposes/persists the
 * result. It never touches the adaptive limiter or decision engine.
 */
@Component
@ConditionalOnExpression("${ml-service.evaluation-only.enabled:false} && !${adaptive.enabled:false}")
public class MlOnlyEvaluationScheduler implements CompletedWindowListener {

    private static final Logger log = LoggerFactory.getLogger(MlOnlyEvaluationScheduler.class);

    private final CompletedWindowStore completedWindowStore;
    private final AnomalyAssessmentProvider anomalyAssessmentProvider;
    private final MetricsToFeaturesMapper featuresMapper;
    private final DashboardHistoryService historyService;
    private final MlOnlyAnomalyStatusHolder statusHolder;

    private final AtomicBoolean evaluating = new AtomicBoolean(false);
    private final AtomicLong lastProcessedWindowSequence = new AtomicLong(Long.MIN_VALUE);

    public MlOnlyEvaluationScheduler(CompletedWindowStore completedWindowStore,
            AnomalyAssessmentProvider anomalyAssessmentProvider,
            MetricsToFeaturesMapper featuresMapper,
            DashboardHistoryService historyService,
            MlOnlyAnomalyStatusHolder statusHolder) {
        this.completedWindowStore = completedWindowStore;
        this.anomalyAssessmentProvider = anomalyAssessmentProvider;
        this.featuresMapper = featuresMapper;
        this.historyService = historyService;
        this.statusHolder = statusHolder;
    }

    @Override
    public void onWindowPublished(TrafficMetricsDto window) {
        evaluate();
    }

    @Scheduled(fixedDelayString = "${ml-service.evaluation-only.poll-interval-ms:5000}",
            initialDelayString = "${ml-service.evaluation-only.initial-delay-ms:5000}")
    public void poll() {
        evaluate();
    }

    public void evaluate() {
        if (!evaluating.compareAndSet(false, true)) {
            return;
        }
        try {
            evaluatePendingWindows();
        } catch (RuntimeException ex) {
            log.warn("ML-only evaluation failed; keeping gateway/limits unchanged", ex);
        } finally {
            evaluating.set(false);
        }
    }

    private void evaluatePendingWindows() {
        while (true) {
            TrafficMetricsDto metrics = completedWindowStore.peekFirst();
            if (metrics == null) {
                return;
            }
            long sequence = metrics.getWindowSequence();
            if (sequence <= lastProcessedWindowSequence.get()) {
                completedWindowStore.ack(metrics);
                continue;
            }
            TrafficAssessment traffic = trafficAssessment(metrics);
            TrafficFeaturesRequest features = featuresMapper.toRequest(traffic);
            AnomalyAssessment anomaly;
            String unavailableReason = null;
            try {
                anomaly = anomalyAssessmentProvider.assess(traffic);
            } catch (RuntimeException ex) {
                anomaly = AnomalyAssessment.unavailable();
                unavailableReason = "ML assessment failed (" + ex.getClass().getSimpleName() + ")";
                log.warn("ML-only assessment failed for window {}; keeping gateway/limits unchanged", sequence, ex);
            }
            if (anomaly == null) {
                anomaly = AnomalyAssessment.unavailable();
            }
            if (!anomaly.isAvailable() && unavailableReason == null) {
                unavailableReason = "ML assessment unavailable";
            }
            Instant evaluatedAt = Instant.now();
            statusHolder.update(new MlOnlyAnomalyStatusHolder.Snapshot(sequence, evaluatedAt, traffic, features, anomaly, unavailableReason));
            try {
                historyService.recordAnomalyAssessment(metrics, anomaly, features, evaluatedAt, unavailableReason);
            } catch (RuntimeException ex) {
                log.warn("Unable to record ML-only anomaly history for window {}", sequence, ex);
            }
            completedWindowStore.ack(metrics);
            lastProcessedWindowSequence.set(sequence);
            log.debug("ML-only evaluation window={} prediction={} anomaly={} score={}",
                    sequence, anomaly.getPrediction(), anomaly.getIsAnomaly(), anomaly.getAnomalyScore());
        }
    }

    private static TrafficAssessment trafficAssessment(TrafficMetricsDto metrics) {
        return new TrafficAssessment(
                metrics.getCurrentRequestRate(),
                metrics.getEwmaRequestRate(),
                metrics.getErrorRate(),
                metrics.getTotalRequests(),
                metrics.getAllowedRequests(),
                metrics.getRejectedRequests(),
                metrics.getWindowRequestCount(),
                metrics.getClientErrorRate(),
                metrics.getWindowSequence(),
                metrics.getWindowDurationSeconds(),
                metrics.getWindowRejectedRate());
    }

    public long getLastProcessedWindowSequence() {
        return lastProcessedWindowSequence.get();
    }
}
