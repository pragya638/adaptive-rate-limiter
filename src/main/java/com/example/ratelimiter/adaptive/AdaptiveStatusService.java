package com.example.ratelimiter.adaptive;

import java.time.Instant;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.example.ratelimiter.adaptive.client.TrafficFeaturesRequest;
import com.example.ratelimiter.adaptive.mapping.MetricsToFeaturesMapper;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusSnapshot;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusStore;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusStore.Read;
import com.example.ratelimiter.config.RateLimitProperties;
import com.example.ratelimiter.monitoring.MonitoringService;
import com.example.ratelimiter.monitoring.TrafficMetricsDto;

@Service
public class AdaptiveStatusService {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveStatusService.class);

    private final RateLimitProperties rateLimitProperties;
    private final AdaptiveEngineProperties engineProperties;
    private final MonitoringService monitoringService;
    private final ObjectProvider<AdaptiveLimitAdvisor> advisorProvider;
    private final ObjectProvider<AdaptiveStatusStore> statusStoreProvider;
    private final MetricsToFeaturesMapper featuresMapper;
    private final ObjectProvider<MlOnlyAnomalyStatusHolder> mlOnlyStatusHolderProvider;

    public AdaptiveStatusService(RateLimitProperties rateLimitProperties,
            AdaptiveEngineProperties engineProperties,
            MonitoringService monitoringService,
            ObjectProvider<AdaptiveLimitAdvisor> advisorProvider,
            ObjectProvider<AdaptiveStatusStore> statusStoreProvider,
            MetricsToFeaturesMapper featuresMapper,
            ObjectProvider<MlOnlyAnomalyStatusHolder> mlOnlyStatusHolderProvider) {
        this.rateLimitProperties = rateLimitProperties;
        this.engineProperties = engineProperties;
        this.monitoringService = monitoringService;
        this.advisorProvider = advisorProvider;
        this.statusStoreProvider = statusStoreProvider;
        this.featuresMapper = featuresMapper;
        this.mlOnlyStatusHolderProvider = mlOnlyStatusHolderProvider;
    }

    public AdaptiveStatusDto snapshot() {
        AdaptiveLimitAdvisor advisor = advisorProvider.getIfAvailable();
        boolean enabled = advisor != null;
        TrafficMetricsDto metrics = monitoringService.getMetrics();
        int currentLimit = enabled ? advisor.getCurrentLimit() : rateLimitProperties.getMaxRequests();

        Read status = readStatus();
        AdaptiveStatusSnapshot shared = status.snapshot().orElse(null);
        String statusSource = status.source().name();
        if (!enabled) {
            return fromSharedOrStatic(shared, currentLimit, metrics, statusSource);
        }

        AdaptiveDecision localDecision = advisor.getLastDecision();
        AnomalyAssessment localAnomaly = advisor.getLastAnomalyAssessment();
        TrafficAssessment localTraffic = advisor.getLastTrafficAssessment();
        Instant localEval = advisor.getLastEvaluationAt();
        Instant localAdapt = advisor.getLastAdaptationAt();

        boolean useShared = shouldUseShared(shared, advisor);
        AdaptiveStatusDto.AnomalyStatus anomaly = useShared && shared.latestAnomaly() != null
                ? anomalyStatus(shared.latestAnomaly(), shared.latestTraffic(), shared.latestFeatureVector())
                : anomalyStatus(localAnomaly, localTraffic);
        AdaptiveStatusDto.FeatureVectorStatus features = useShared && shared.latestFeatureVector() != null
                ? featureVector(shared.latestFeatureVector())
                : featureVector(localTraffic);
        AdaptiveStatusDto.DecisionStatus decision = useShared && shared.lastDecision() != null
                ? decisionStatus(shared.lastDecision())
                : decisionStatus(localDecision);
        Instant evalAt = useShared ? shared.lastEvaluationAt() : localEval;
        Instant adaptAt = useShared ? shared.lastAdaptationAt() : localAdapt;
        AdaptiveStatusDto.TrafficWindowStatus window = useShared && shared.latestTraffic() != null
                ? trafficWindow(shared.latestTraffic())
                : trafficWindow(metrics);

        return new AdaptiveStatusDto(
                true,
                "ADAPTIVE",
                currentLimit,
                engineProperties.getMinLimit(),
                engineProperties.getMaxLimit(),
                engineProperties.getInitialLimit(),
                evalAt,
                adaptAt,
                anomaly,
                features,
                window,
                decision,
                statusSource);
    }

    private AdaptiveStatusDto fromSharedOrStatic(AdaptiveStatusSnapshot shared, int currentLimit,
            TrafficMetricsDto metrics, String statusSource) {
        MlOnlyAnomalyStatusHolder.Snapshot mlOnly = mlOnlyStatusHolderProvider == null ? null
                : Optional.ofNullable(mlOnlyStatusHolderProvider.getIfAvailable())
                    .map(MlOnlyAnomalyStatusHolder::get).orElse(null);
        AdaptiveStatusDto.TrafficWindowStatus window = shared != null && shared.latestTraffic() != null
                ? trafficWindow(shared.latestTraffic())
                : trafficWindow(metrics);
        if (shared == null) {
            if (mlOnly != null) {
                AdaptiveStatusDto.TrafficWindowStatus mlWindow = mlOnlyWindow(metrics, mlOnly);
                return new AdaptiveStatusDto(false, "ML_ONLY", currentLimit,
                        engineProperties.getMinLimit(), engineProperties.getMaxLimit(), engineProperties.getInitialLimit(),
                        mlOnly.evaluatedAt(), null, anomalyStatus(mlOnly), featureVector(mlOnly), mlWindow, null,
                        "LOCAL_MEMORY");
            }
            return new AdaptiveStatusDto(false, "STATIC", currentLimit,
                    engineProperties.getMinLimit(), engineProperties.getMaxLimit(), engineProperties.getInitialLimit(),
                    null, null, null, null, window, null, statusSource);
        }
        return new AdaptiveStatusDto(
                false,
                mlOnly != null ? "ML_ONLY" : "STATIC",
                currentLimit,
                engineProperties.getMinLimit(),
                engineProperties.getMaxLimit(),
                engineProperties.getInitialLimit(),
                mlOnly != null ? mlOnly.evaluatedAt() : shared.lastEvaluationAt(),
                shared.lastAdaptationAt(),
                mlOnly != null ? anomalyStatus(mlOnly) : anomalyStatus(shared.latestAnomaly(), shared.latestTraffic(), shared.latestFeatureVector()),
                mlOnly != null ? featureVector(mlOnly) : featureVector(shared.latestFeatureVector()),
                mlOnly != null ? mlOnlyWindow(metrics, mlOnly) : window,
                decisionStatus(shared.lastDecision()),
                mlOnly != null ? "LOCAL_MEMORY" : statusSource);
    }

    private boolean shouldUseShared(AdaptiveStatusSnapshot shared, AdaptiveLimitAdvisor advisor) {
        if (shared == null) {
            return false;
        }
        long localSequence = advisor.getLastProcessedWindowSequence();
        if (shared.windowSequence() > localSequence) {
            return true;
        }
        if (shared.windowSequence() < localSequence) {
            return false;
        }
        Instant localEval = advisor.getLastEvaluationAt();
        Instant sharedEval = shared.lastEvaluationAt();
        if (sharedEval == null) {
            return localEval == null;
        }
        return localEval == null || !sharedEval.isBefore(localEval);
    }

    private Read readStatus() {
        if (statusStoreProvider == null) {
            return new Read(Optional.empty(), AdaptiveStatusStore.Source.NONE);
        }
        try {
            AdaptiveStatusStore store = statusStoreProvider.getIfAvailable();
            if (store == null) {
                return new Read(Optional.empty(), AdaptiveStatusStore.Source.NONE);
            }
            return store.read();
        } catch (RuntimeException ex) {
            log.debug("Unable to read adaptive status: {}", ex.toString());
            return new Read(Optional.empty(), AdaptiveStatusStore.Source.LOCAL_FALLBACK);
        }
    }

    private AdaptiveStatusDto.AnomalyStatus anomalyStatus(AnomalyAssessment assessment, TrafficAssessment traffic) {
        if (assessment == null) {
            return null;
        }
        TrafficFeaturesRequest features = featuresMapper.toRequest(traffic);
        return new AdaptiveStatusDto.AnomalyStatus(
                assessment.isAvailable(),
                assessment.getIsAnomaly(),
                assessment.getAnomalyScore(),
                assessment.getPrediction(),
                assessment.getModel(),
                assessment.getModelVersion(),
                assessment.getPredictionTimestamp(),
                assessment.isAvailable() ? "AVAILABLE" : "UNAVAILABLE",
                assessment.isAvailable() ? null : "ML assessment unavailable",
                trafficWindow(traffic),
                featureVector(features));
    }

    private AdaptiveStatusDto.AnomalyStatus anomalyStatus(AdaptiveStatusSnapshot.AnomalySnapshot assessment,
            AdaptiveStatusSnapshot.TrafficSnapshot traffic, AdaptiveStatusSnapshot.FeatureVectorSnapshot features) {
        if (assessment == null) {
            return null;
        }
        return new AdaptiveStatusDto.AnomalyStatus(
                assessment.available(),
                assessment.isAnomaly(),
                assessment.anomalyScore(),
                assessment.prediction(),
                assessment.model(),
                assessment.modelVersion(),
                assessment.predictionTimestamp(),
                assessment.status() == null ? (assessment.available() ? "AVAILABLE" : "UNAVAILABLE") : assessment.status(),
                assessment.unavailableReason(),
                trafficWindow(traffic),
                featureVector(features));
    }

    private AdaptiveStatusDto.AnomalyStatus anomalyStatus(MlOnlyAnomalyStatusHolder.Snapshot mlOnly) {
        AnomalyAssessment assessment = mlOnly.assessment();
        return new AdaptiveStatusDto.AnomalyStatus(
                assessment != null && assessment.isAvailable(),
                assessment == null ? null : assessment.getIsAnomaly(),
                assessment == null ? null : assessment.getAnomalyScore(),
                assessment == null ? null : assessment.getPrediction(),
                assessment == null ? null : assessment.getModel(),
                assessment == null ? null : assessment.getModelVersion(),
                assessment == null ? null : assessment.getPredictionTimestamp(),
                assessment != null && assessment.isAvailable() ? "AVAILABLE" : "UNAVAILABLE",
                mlOnly.unavailableReason(),
                trafficWindow(mlOnly.traffic()),
                featureVector(mlOnly.features()));
    }

    private AdaptiveStatusDto.FeatureVectorStatus featureVector(TrafficAssessment traffic) {
        return featureVector(featuresMapper.toRequest(traffic));
    }

    private AdaptiveStatusDto.FeatureVectorStatus featureVector(TrafficFeaturesRequest request) {
        if (request == null) {
            return null;
        }
        return new AdaptiveStatusDto.FeatureVectorStatus(
                request.getRequestRate(),
                request.getErrorRate(),
                request.getBurstRatio(),
                request.getRequestCount());
    }

    private AdaptiveStatusDto.FeatureVectorStatus featureVector(AdaptiveStatusSnapshot.FeatureVectorSnapshot vector) {
        if (vector == null) {
            return null;
        }
        return new AdaptiveStatusDto.FeatureVectorStatus(
                vector.requestRate(), vector.errorRate(), vector.burstRatio(), vector.requestCount());
    }

    private AdaptiveStatusDto.FeatureVectorStatus featureVector(MlOnlyAnomalyStatusHolder.Snapshot mlOnly) {
        return featureVector(mlOnly.features());
    }

    private AdaptiveStatusDto.TrafficWindowStatus trafficWindow(TrafficMetricsDto metrics) {
        if (metrics == null) {
            return null;
        }
        return new AdaptiveStatusDto.TrafficWindowStatus(
                metrics.getWindowSequence(),
                metrics.getWindowStart(),
                metrics.getWindowEnd(),
                metrics.getWindowDurationSeconds(),
                metrics.getWindowRequestCount(),
                metrics.getWindowAllowedRequests(),
                metrics.getWindowRejectedRequests(),
                metrics.getClientErrorRate(),
                metrics.getCurrentRequestRate(),
                metrics.getEwmaRequestRate());
    }

    private AdaptiveStatusDto.TrafficWindowStatus trafficWindow(AdaptiveStatusSnapshot.TrafficSnapshot metrics) {
        if (metrics == null) {
            return null;
        }
        return new AdaptiveStatusDto.TrafficWindowStatus(
                metrics.sequence(),
                metrics.start(),
                metrics.end(),
                metrics.durationSeconds(),
                metrics.requestCount(),
                metrics.allowedRequests(),
                metrics.rejectedRequests(),
                metrics.clientErrorRate(),
                metrics.requestRate(),
                metrics.ewmaRequestRate());
    }

    private AdaptiveStatusDto.TrafficWindowStatus trafficWindow(TrafficAssessment traffic) {
        if (traffic == null) {
            return null;
        }
        return new AdaptiveStatusDto.TrafficWindowStatus(
                traffic.getWindowSequence() == null ? 0L : traffic.getWindowSequence(),
                null,
                null,
                traffic.getWindowDurationSeconds() == null ? 0.0 : traffic.getWindowDurationSeconds(),
                traffic.getEffectiveRequestCount() == null ? 0L : traffic.getEffectiveRequestCount(),
                traffic.getAllowedRequests() == null ? 0L : traffic.getAllowedRequests(),
                traffic.getRejectedRequests() == null ? 0L : traffic.getRejectedRequests(),
                traffic.getEffectiveErrorRate() == null ? 0.0 : traffic.getEffectiveErrorRate(),
                traffic.getCurrentRequestRate() == null ? 0.0 : traffic.getCurrentRequestRate(),
                traffic.getEwmaRequestRate() == null ? 0.0 : traffic.getEwmaRequestRate());
    }

    private AdaptiveStatusDto.TrafficWindowStatus mlOnlyWindow(TrafficMetricsDto current, MlOnlyAnomalyStatusHolder.Snapshot mlOnly) {
        if (mlOnly.traffic() != null && mlOnly.traffic().getWindowSequence() != null) {
            return trafficWindow(mlOnly.traffic());
        }
        return trafficWindow(current);
    }

    private AdaptiveStatusDto.DecisionStatus decisionStatus(AdaptiveDecision decision) {
        if (decision == null) {
            return null;
        }
        return new AdaptiveStatusDto.DecisionStatus(
                decision.getAction() == null ? null : decision.getAction().name(),
                decision.getCurrentLimit(),
                decision.getProposedLimit(),
                decision.getReasonCode(),
                decision.getExplanation(),
                decision.getEvaluatedAt());
    }

    private AdaptiveStatusDto.DecisionStatus decisionStatus(AdaptiveStatusSnapshot.DecisionSnapshot decision) {
        if (decision == null) {
            return null;
        }
        return new AdaptiveStatusDto.DecisionStatus(
                decision.action(),
                decision.previousLimit(),
                decision.appliedLimit(),
                decision.reasonCode(),
                decision.explanation(),
                decision.evaluatedAt());
    }
}
