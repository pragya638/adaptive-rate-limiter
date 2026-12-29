package com.example.ratelimiter.adaptive.integration;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.adaptive.AdaptiveDecision;
import com.example.ratelimiter.adaptive.AdaptiveLimitAdvisor;
import com.example.ratelimiter.adaptive.AnomalyAssessment;
import com.example.ratelimiter.adaptive.AnomalyAssessmentProvider;
import com.example.ratelimiter.adaptive.DecisionAction;
import com.example.ratelimiter.adaptive.TrafficAssessment;
import com.example.ratelimiter.adaptive.client.TrafficFeaturesRequest;
import com.example.ratelimiter.adaptive.lock.AdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.lock.NoopAdaptiveEvaluationLock;
import com.example.ratelimiter.adaptive.mapping.MetricsToFeaturesMapper;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusOutboxStore;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusSnapshot;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusStore;
import com.example.ratelimiter.history.DashboardHistoryService;
import com.example.ratelimiter.monitoring.CompletedWindowListener;
import com.example.ratelimiter.monitoring.CompletedWindowStore;
import com.example.ratelimiter.monitoring.TrafficMetricsDto;

@Component
@ConditionalOnProperty(name = "adaptive.enabled", havingValue = "true")
public class AdaptiveEvaluationScheduler implements CompletedWindowListener {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveEvaluationScheduler.class);

    private final CompletedWindowStore completedWindowStore;
    private final AnomalyAssessmentProvider anomalyAssessmentProvider;
    private final AdaptiveLimitAdvisor advisor;
    private final AdaptiveEvaluationLock evaluationLock;
    private final DashboardHistoryService historyService;
    private final AdaptiveStatusStore statusStore;
    private final AdaptiveStatusOutboxStore outboxStore;
    private final MetricsToFeaturesMapper featuresMapper;
    private final String evaluatorInstanceId;

    private final AtomicBoolean evaluating = new AtomicBoolean(false);
    private volatile EvaluationFaultInjector faultInjector = EvaluationFaultInjector.NONE;

    private record PendingStatus(TrafficMetricsDto metrics, TrafficAssessment traffic,
            AnomalyAssessment anomaly, AdaptiveDecision decision) {
    }

    public AdaptiveEvaluationScheduler(CompletedWindowStore completedWindowStore,
            AnomalyAssessmentProvider anomalyAssessmentProvider, AdaptiveLimitAdvisor advisor) {
        this(completedWindowStore, anomalyAssessmentProvider, advisor, new NoopAdaptiveEvaluationLock(),
                null, null, null, new MetricsToFeaturesMapper());
    }

    public AdaptiveEvaluationScheduler(CompletedWindowStore completedWindowStore,
            AnomalyAssessmentProvider anomalyAssessmentProvider, AdaptiveLimitAdvisor advisor,
            AdaptiveEvaluationLock evaluationLock) {
        this(completedWindowStore, anomalyAssessmentProvider, advisor, evaluationLock,
                null, null, null, new MetricsToFeaturesMapper());
    }

    @Autowired
    public AdaptiveEvaluationScheduler(CompletedWindowStore completedWindowStore,
            AnomalyAssessmentProvider anomalyAssessmentProvider, AdaptiveLimitAdvisor advisor,
            AdaptiveEvaluationLock evaluationLock,
            ObjectProvider<DashboardHistoryService> historyServiceProvider,
            ObjectProvider<AdaptiveStatusStore> statusStoreProvider,
            ObjectProvider<AdaptiveStatusOutboxStore> outboxStoreProvider,
            ObjectProvider<MetricsToFeaturesMapper> featuresMapperProvider) {
        this(completedWindowStore, anomalyAssessmentProvider, advisor, evaluationLock,
                historyServiceProvider == null ? null : historyServiceProvider.getIfAvailable(),
                statusStoreProvider == null ? null : statusStoreProvider.getIfAvailable(),
                outboxStoreProvider == null ? null : outboxStoreProvider.getIfAvailable(),
                featuresMapperProvider == null ? new MetricsToFeaturesMapper()
                        : featuresMapperProvider.getIfAvailable(MetricsToFeaturesMapper::new));
    }

    public AdaptiveEvaluationScheduler(CompletedWindowStore completedWindowStore,
            AnomalyAssessmentProvider anomalyAssessmentProvider, AdaptiveLimitAdvisor advisor,
            AdaptiveEvaluationLock evaluationLock, DashboardHistoryService historyService) {
        this(completedWindowStore, anomalyAssessmentProvider, advisor, evaluationLock,
                historyService, null, null, new MetricsToFeaturesMapper());
    }

    public AdaptiveEvaluationScheduler(CompletedWindowStore completedWindowStore,
            AnomalyAssessmentProvider anomalyAssessmentProvider, AdaptiveLimitAdvisor advisor,
            AdaptiveEvaluationLock evaluationLock, DashboardHistoryService historyService,
            AdaptiveStatusStore statusStore, MetricsToFeaturesMapper featuresMapper) {
        this(completedWindowStore, anomalyAssessmentProvider, advisor, evaluationLock,
                historyService, statusStore, null, featuresMapper);
    }

    public AdaptiveEvaluationScheduler(CompletedWindowStore completedWindowStore,
            AnomalyAssessmentProvider anomalyAssessmentProvider, AdaptiveLimitAdvisor advisor,
            AdaptiveEvaluationLock evaluationLock, DashboardHistoryService historyService,
            AdaptiveStatusStore statusStore, AdaptiveStatusOutboxStore outboxStore,
            MetricsToFeaturesMapper featuresMapper) {
        this.completedWindowStore = completedWindowStore;
        this.anomalyAssessmentProvider = anomalyAssessmentProvider;
        this.advisor = advisor;
        this.evaluationLock = evaluationLock;
        this.historyService = historyService;
        this.statusStore = statusStore;
        this.outboxStore = outboxStore;
        this.featuresMapper = featuresMapper == null ? new MetricsToFeaturesMapper() : featuresMapper;
        this.evaluatorInstanceId = resolveInstanceId();
    }

    @Autowired(required = false)
    public void setFaultInjector(EvaluationFaultInjector faultInjector) {
        this.faultInjector = faultInjector == null ? EvaluationFaultInjector.NONE : faultInjector;
    }

    public String getEvaluatorInstanceId() {
        return evaluatorInstanceId;
    }

    @Override
    public void onWindowPublished(TrafficMetricsDto window) {
        evaluate();
    }

    public void evaluate() {
        if (!evaluating.compareAndSet(false, true)) {
            log.debug("Skipping adaptive evaluation because a previous evaluation is still running");
            return;
        }
        try {
            reconcilePendingStatus();
            evaluatePendingWindows();
        } catch (RuntimeException ex) {
            log.warn("Adaptive evaluation failed; keeping the current limit", ex);
        } finally {
            evaluating.set(false);
        }
    }

    /**
     * Recovers durable pending publications after a restart or an earlier
     * publication failure. The method only publishes while it holds a valid
     * leader lease. Entries prepared by an older lease are rebased onto the
     * current lease before publication; the original evaluator identity and
     * window/decision payload are preserved, and the normal CAS/fencing checks
     * still apply. A stale entry is removed only when the shared status already
     * proves it was published or superseded.
     */
    @Scheduled(fixedDelayString = "${adaptive.status-outbox-recovery-interval:30s}",
            initialDelayString = "${adaptive.status-outbox-recovery-initial-delay:30s}")
    public void reconcilePendingStatus() {
        if (outboxStore == null || statusStore == null) {
            return;
        }
        if (!evaluationLock.tryAcquire()) {
            return;
        }
        try {
            if (!evaluationLock.renew() || !evaluationLock.isValid()) {
                return;
            }
            for (AdaptiveStatusSnapshot pending : outboxStore.pending()) {
                publishPending(pending, pending);
            }
        } catch (RuntimeException ex) {
            log.warn("Adaptive status outbox reconciliation failed; pending publications remain durable", ex);
        } finally {
            evaluationLock.release();
        }
    }

    private void evaluatePendingWindows() {
        int evaluated = 0;
        while (true) {
            TrafficMetricsDto metrics = completedWindowStore.peekFirst();
            if (metrics == null) {
                break;
            }

            long sequence = metrics.getWindowSequence();
            if (!evaluationLock.tryAcquire()) {
                log.debug("Skipping adaptive evaluation because another instance holds the leader lock");
                break;
            }

            try {
                if (!evaluationLock.renew() || !evaluationLock.isValid()) {
                    log.debug("Leader lease lost before processing window {}; keeping it for retry", sequence);
                    break;
                }
                boolean alreadyProcessed = advisor.isProcessedSequence(sequence);
                if (alreadyProcessed) {
                    AdaptiveStatusSnapshot recovery = pendingOrRecoveredSnapshot(metrics, sequence);
                    if (recovery != null && !prepareDurably(recovery)) {
                        log.warn("Window {} was already evaluated but its durable status preparation failed; will retry",
                                sequence);
                        break;
                    }
                    faultInjector.beforeAck(sequence);
                    if (!completedWindowStore.ack(metrics, evaluationLock::isValid)) {
                        log.warn("Window sequence {} already evaluated but ack was refused/failure; will retry", sequence);
                        break;
                    }
                    faultInjector.afterAck(sequence);
                    if (recovery != null) {
                        publishPending(recovery, recovery);
                    }
                    log.debug("Skipping window sequence {} because the engine reports it as already evaluated; acked",
                            sequence);
                    continue;
                }

                faultInjector.beforeEvaluation(sequence);
                PendingStatus pending = evaluateWindow(metrics, sequence);
                if (!evaluationLock.renew() || !evaluationLock.isValid()) {
                    log.warn("Leader lease lost after evaluating window {}; leaving it for retry/dedupe", sequence);
                    break;
                }
                AdaptiveStatusSnapshot snapshot = buildStatusSnapshot(pending);
                if (snapshot != null && !prepareDurably(snapshot)) {
                    log.warn("Window {} evaluated but its durable status preparation failed; keeping it for retry",
                            sequence);
                    break;
                }
                recordHistory(pending);
                faultInjector.beforeAck(sequence);
                if (!completedWindowStore.ack(metrics, evaluationLock::isValid)) {
                    log.warn("Window {} evaluated but ack failed or leader lost; leaving for retry/dedupe", sequence);
                    break;
                }
                faultInjector.afterAck(sequence);
                evaluated++;
                if (snapshot != null) {
                    publishPending(snapshot, snapshot);
                }
            } catch (RuntimeException ex) {
                log.warn("Adaptive evaluation failed for window {}; keeping it for retry", sequence, ex);
                break;
            } finally {
                evaluationLock.release();
            }
        }

        if (evaluated > 0) {
            log.debug("Adaptive evaluation processed {} completed window(s)", evaluated);
        }
    }

    private AdaptiveStatusSnapshot pendingOrRecoveredSnapshot(TrafficMetricsDto metrics, long sequence) {
        if (outboxStore != null) {
            Optional<AdaptiveStatusSnapshot> pending = outboxStore.pendingFor(sequence);
            if (pending.isPresent()) {
                return pending.get();
            }
        }
        // Without a durable outbox there is no write-ahead record to recover.
        // Keep the pre-Phase-D behaviour for that configuration: acknowledge
        // an already-evaluated window without synthesizing a new publication.
        if (outboxStore == null || statusStore == null) {
            return null;
        }
        TrafficAssessment traffic = trafficAssessment(metrics);
        AdaptiveDecision decision = advisor.getLastDecision();
        AnomalyAssessment anomaly = advisor.getLastAnomalyAssessment();
        if (anomaly == null) {
            anomaly = AnomalyAssessment.unavailable();
        }
        if (advisor.getLastProcessedWindowSequence() == sequence && decision != null
                && !"COOLDOWN_ACTIVE".equals(decision.getReasonCode())) {
            recordHistory(new PendingStatus(metrics, traffic, anomaly, decision));
        } else {
            int currentLimit = advisor.getCurrentLimit();
            decision = new AdaptiveDecision(DecisionAction.KEEP_LIMIT, currentLimit, currentLimit,
                    "ACKNOWLEDGED_WINDOW_RECOVERED",
                    "Acknowledged window recovered into shared status after evaluation.", Instant.now());
        }
        return buildStatusSnapshot(new PendingStatus(metrics, traffic, anomaly, decision));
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

    private PendingStatus evaluateWindow(TrafficMetricsDto metrics, long sequence) {
        TrafficAssessment traffic = trafficAssessment(metrics);

        AnomalyAssessment anomaly = anomalyAssessmentProvider.assess(traffic);
        AdaptiveDecision decision = advisor.evaluateAndApply(
                traffic, anomaly, evaluationLock.fence(), sequence);

        log.debug("Adaptive evaluation window={} action={} currentLimit={} proposedLimit={} reason={}",
                metrics.getWindowSequence(), decision.getAction(), decision.getCurrentLimit(),
                decision.getProposedLimit(), decision.getReasonCode());

        return new PendingStatus(metrics, traffic, anomaly, decision);
    }

    private void recordHistory(PendingStatus pending) {
        if (historyService == null) {
            return;
        }
        try {
            historyService.recordEvaluation(pending.metrics(), pending.anomaly(), pending.decision(),
                    advisor.getCurrentLimit(), featuresMapper.toRequest(pending.traffic()));
        } catch (RuntimeException ex) {
            log.warn("Unable to record adaptive history for window {}", pending.metrics().getWindowSequence(), ex);
        }
    }

    private boolean prepareDurably(AdaptiveStatusSnapshot snapshot) {
        if (outboxStore != null) {
            return outboxStore.prepare(snapshot);
        }
        return true;
    }

    private void publishPending(AdaptiveStatusSnapshot pending, AdaptiveStatusSnapshot original) {
        if (statusStore == null) {
            return;
        }
        if (!evaluationLock.isValid()) {
            log.warn("Skipping shared adaptive status publish for window {} because leader lock is no longer valid",
                    pending.windowSequence());
            return;
        }
        AdaptiveStatusSnapshot candidate = pending.leaderFence() == evaluationLock.fence()
                ? pending : rebase(pending);
        try {
            boolean published = statusStore.publishIfNewer(candidate);
            if (published || isPublishedOrSuperseded(candidate)) {
                if (outboxStore != null) {
                    outboxStore.remove(original);
                }
            } else {
                log.warn("Failed to publish durable adaptive status for window {}; pending entry retained",
                        candidate.windowSequence());
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to publish durable adaptive status for window {}; pending entry retained",
                    candidate.windowSequence(), ex);
        }
    }

    private AdaptiveStatusSnapshot buildStatusSnapshot(PendingStatus pending) {
        TrafficMetricsDto metrics = pending.metrics();
        TrafficAssessment traffic = pending.traffic();
        AnomalyAssessment anomaly = pending.anomaly();
        AdaptiveDecision decision = pending.decision();
        if (statusStore == null || decision == null) {
            return null;
        }
        if ("COOLDOWN_ACTIVE".equals(decision.getReasonCode())) {
            return null;
        }
        if (!evaluationLock.isValid()) {
            log.warn("Skipping shared adaptive status for window {} because leader lock is no longer valid",
                    metrics.getWindowSequence());
            return null;
        }
        TrafficFeaturesRequest features = featuresMapper.toRequest(traffic);
        return new AdaptiveStatusSnapshot(
                AdaptiveStatusSnapshot.SCHEMA_VERSION,
                Instant.now(),
                evaluatorInstanceId,
                evaluationLock.fence(),
                metrics.getWindowSequence(),
                advisor.getLastEvaluationAt(),
                advisor.getLastAdaptationAt(),
                advisor.getCurrentLimit(),
                new AdaptiveStatusSnapshot.DecisionSnapshot(
                        decision.getAction() == null ? null : decision.getAction().name(),
                        decision.getCurrentLimit(),
                        decision.getProposedLimit(),
                        decision.getReasonCode(),
                        decision.getExplanation(),
                        decision.getEvaluatedAt()),
                new AdaptiveStatusSnapshot.AnomalySnapshot(
                        anomaly != null && anomaly.isAvailable(),
                        anomaly == null ? null : anomaly.getIsAnomaly(),
                        anomaly == null ? null : anomaly.getAnomalyScore(),
                        anomaly == null ? null : anomaly.getPrediction(),
                        anomaly == null ? null : anomaly.getModel(),
                        anomaly == null ? null : anomaly.getModelVersion(),
                        anomaly == null ? null : anomaly.getPredictionTimestamp(),
                        anomaly != null && anomaly.isAvailable() ? "AVAILABLE" : "UNAVAILABLE",
                        anomaly != null && anomaly.isAvailable() ? null : "ML assessment unavailable"),
                new AdaptiveStatusSnapshot.TrafficSnapshot(
                        metrics.getWindowSequence(),
                        metrics.getWindowStart(),
                        metrics.getWindowEnd(),
                        metrics.getWindowDurationSeconds(),
                        metrics.getWindowRequestCount(),
                        metrics.getWindowAllowedRequests(),
                        metrics.getWindowRejectedRequests(),
                        metrics.getClientErrorRate(),
                        metrics.getCurrentRequestRate(),
                        metrics.getEwmaRequestRate()),
                new AdaptiveStatusSnapshot.FeatureVectorSnapshot(
                        features == null ? 0.0 : features.getRequestRate(),
                        features == null ? 0.0 : features.getErrorRate(),
                        features == null ? 0.0 : features.getBurstRatio(),
                        features == null ? 0L : features.getRequestCount()));
    }

    private AdaptiveStatusSnapshot rebase(AdaptiveStatusSnapshot pending) {
        return new AdaptiveStatusSnapshot(
                pending.schemaVersion(),
                Instant.now(),
                pending.evaluatorInstanceId(),
                evaluationLock.fence(),
                pending.windowSequence(),
                pending.lastEvaluationAt(),
                pending.lastAdaptationAt(),
                pending.currentLimit(),
                pending.lastDecision(),
                pending.latestAnomaly(),
                pending.latestTraffic(),
                pending.latestFeatureVector());
    }

    private boolean isPublishedOrSuperseded(AdaptiveStatusSnapshot candidate) {
        if (statusStore == null) {
            return false;
        }
        try {
            AdaptiveStatusStore.Read read = statusStore.read();
            if (read.source() == AdaptiveStatusStore.Source.LOCAL_FALLBACK) {
                return false;
            }
            return read.snapshot().map(current -> current.leaderFence() > candidate.leaderFence()
                    || (current.leaderFence() == candidate.leaderFence()
                            && current.windowSequence() >= candidate.windowSequence()))
                    .orElse(false);
        } catch (RuntimeException ex) {
            log.warn("Could not confirm adaptive status publication for window {}: {}",
                    candidate.windowSequence(), ex.toString());
            return false;
        }
    }

    private static String resolveInstanceId() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            host = System.getenv("COMPUTERNAME");
        }
        if (host == null || host.isBlank()) {
            host = "adaptive-evaluator";
        }
        return host + "-" + UUID.randomUUID();
    }
}
