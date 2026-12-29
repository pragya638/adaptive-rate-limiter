package com.example.ratelimiter.gateway.adaptive;

import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.adaptive.AnomalyAssessment;
import com.example.ratelimiter.adaptive.AnomalyAssessmentProvider;
import com.example.ratelimiter.adaptive.TrafficAssessment;
import com.example.ratelimiter.gateway.telemetry.GatewayTelemetry;

/**
 * Bridges the Isolation Forest ML service into the public gateway control loop.
 *
 * <p>Once per observation interval it builds a feature vector from the real
 * gateway traffic observed for each tracked target (request rate, error rate,
 * burst ratio, request count and rejection rate), asks the Python service for a
 * prediction, and
 * — when traffic is classified as anomalous — reduces the target's effective
 * limit through {@link GatewayAdaptiveLimiter#applyAnomalyDecrease}. This is
 * what makes the ML result actually influence rate limiting instead of merely
 * being displayed.
 *
 * <p>The evaluator is inert unless {@code gateway.adaptive.enabled=true},
 * {@code gateway.adaptive.mode=ADAPTIVE} and
 * {@code gateway.adaptive.ml-enabled=true}. When the ML service is unavailable,
 * the assessment is skipped and the EWMA controller remains in charge.
 */
@Component
public class GatewayAnomalyEvaluator {

    private static final Logger log = LoggerFactory.getLogger(GatewayAnomalyEvaluator.class);

    private final GatewayAdaptiveProperties properties;
    private final GatewayAdaptiveLimiter adaptiveLimiter;
    private final AnomalyAssessmentProvider anomalyProvider;
    private final GatewayTelemetry telemetry;

    public GatewayAnomalyEvaluator(GatewayAdaptiveProperties properties,
            GatewayAdaptiveLimiter adaptiveLimiter,
            AnomalyAssessmentProvider anomalyProvider,
            GatewayTelemetry telemetry) {
        this.properties = properties;
        this.adaptiveLimiter = adaptiveLimiter;
        this.anomalyProvider = anomalyProvider;
        this.telemetry = telemetry;
    }

    @Scheduled(initialDelayString = "${gateway.adaptive.observation-interval:30s}",
            fixedDelayString = "${gateway.adaptive.observation-interval:30s}")
    public void evaluate() {
        if (!isActive()) {
            return;
        }
        double windowSeconds = Math.max(1.0, properties.getObservationInterval().toSeconds());
        for (GatewayAdaptiveStatusDto.TargetStatus target : adaptiveLimiter.status().targets()) {
            long windowRequests = target.lastWindowRequests();
            double rate = target.currentRequestRatePerSecond();
            if (windowRequests <= 0L && rate <= 0.0) {
                continue;
            }
            double errorRate = target.windowErrorRate();
            TrafficAssessment assessment = new TrafficAssessment(
                    rate,
                    target.ewmaRequestRatePerSecond(),
                    errorRate,
                    null,
                    null,
                    null,
                    windowRequests,
                    errorRate,
                    null,
                    windowSeconds,
                    target.windowRejectionRate());
            AnomalyAssessment result = anomalyProvider.assess(assessment);
            if (result == null || !result.isAvailable()) {
                continue;
            }
            adaptiveLimiter.recordAnomalyAssessment(
                    target.targetId(), result.isAnomalous(), result.getAnomalyScore(), result.getPrediction());
            if (!result.isAnomalous()) {
                continue;
            }
            double score = result.getAnomalyScore() == null ? 0.0 : result.getAnomalyScore();
            String reason = String.format(Locale.ROOT,
                    "Isolation Forest flagged anomalous traffic (score=%.3f)", score);
            boolean applied = adaptiveLimiter.applyAnomalyDecrease(target.targetId(), score, reason);
            telemetry.recordAnomaly(target.targetId(), score, result.getPrediction(), rate, errorRate,
                    applied ? "REDUCE_LIMIT" : "OBSERVE");
            if (applied) {
                log.info("ML anomaly for target {} reduced the effective gateway limit", target.targetId());
            }
        }
    }

    private boolean isActive() {
        return properties.isEnabled()
                && properties.getMode() == GatewayAdaptiveProperties.Mode.ADAPTIVE
                && properties.isMlEnabled();
    }
}
