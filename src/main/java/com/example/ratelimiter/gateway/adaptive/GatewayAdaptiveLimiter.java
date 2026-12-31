package com.example.ratelimiter.gateway.adaptive;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.monitoring.EwmaCalculator;

/**
 * Source-aware EWMA adaptive controller for the public gateway.
 *
 * <p>Only real gateway requests are counted. A request is recorded when it has
 * a valid target and is about to be checked by the target limiter, so the
 * observed rate describes traffic that would otherwise reach the upstream.
 * HTTP 429 rate-limit rejections are tracked separately as
 * {@code windowRejectionRate} and excluded from {@code windowErrorRate}.
 * Every observation window produces an EWMA sample; sustained calm traffic with
 * meaningful utilisation (at least {@value #MIN_REAL_TRAFFIC_RATE_PER_SECOND}
 * req/s and {@value #MEANINGFUL_UTILISATION_RATIO} of the effective limit)
 * recovers the limit gradually, while idle windows never increase the limit and
 * step it back toward the initial limit. A spike reduces it within the
 * configured bounds and cooldown.
 *
 * <p>The current effective limit is shared through
 * {@link GatewayAdaptiveLimitStore}. The gateway reads that value before each
 * request, so a decision affects subsequent real HTTP requests immediately.
 */
@Component
public class GatewayAdaptiveLimiter {

    private static final Logger log = LoggerFactory.getLogger(GatewayAdaptiveLimiter.class);

    /** Minimum observed RPS for calm traffic to count as real utilisation. */
    static final double MIN_REAL_TRAFFIC_RATE_PER_SECOND = 0.05;
    /** Minimum share of the effective limit that calm traffic must use to recover. */
    static final double MEANINGFUL_UTILISATION_RATIO = 0.10;

    public enum Trend {
        INSUFFICIENT_DATA,
        RISING,
        FALLING,
        STABLE
    }

    public enum Decision {
        KEEP_LIMIT,
        INCREASE_LIMIT,
        DECREASE_LIMIT
    }

    private final GatewayAdaptiveProperties properties;
    private final GatewayAdaptiveLimitStore limitStore;
    private final GatewayDecisionLogStore decisionLogStore;
    private final Clock clock;
    private final ConcurrentHashMap<Long, TargetState> targets = new ConcurrentHashMap<>();
    private final Deque<GatewayAdaptiveDecision> recentDecisions = new ArrayDeque<>();

    public GatewayAdaptiveLimiter(GatewayAdaptiveProperties properties,
            GatewayAdaptiveLimitStore limitStore, Clock clock) {
        this(properties, limitStore, null, clock);
    }

    @Autowired
    public GatewayAdaptiveLimiter(GatewayAdaptiveProperties properties,
            GatewayAdaptiveLimitStore limitStore, GatewayDecisionLogStore decisionLogStore, Clock clock) {
        this.properties = properties;
        this.limitStore = limitStore;
        this.decisionLogStore = decisionLogStore;
        this.clock = clock;
        properties.validate();
        new EwmaCalculator(properties.getEwmaAlpha());
    }

    /**
     * Records an authenticated gateway request against a target. This is
     * allocation-light and never performs I/O.
     */
    public void recordRequest(long targetId, int configuredLimit) {
        if (!isAdaptiveEnabled()) {
            return;
        }
        TargetState state = targetState(targetId, configuredLimit);
        if (state != null) {
            state.pendingRequests.incrementAndGet();
        }
    }

    /**
     * Records an HTTP 429 rate-limit rejection for the target. These are
     * counted in {@code rejection_rate} and excluded from {@code error_rate}.
     */
    public void recordRejection(long targetId) {
        if (!isAdaptiveEnabled()) {
            return;
        }
        TargetState state = targets.get(targetId);
        if (state != null) {
            state.windowRejections.incrementAndGet();
        }
    }

    /**
     * Returns the effective limit the gateway must enforce for this request.
     * When adaptive control is disabled, the target's configured limit is
     * returned unchanged.
     */
    public int effectiveLimit(long targetId, int configuredLimit) {
        int ceiling = Math.max(1, configuredLimit);
        if (!isAdaptiveEnabled()) {
            return ceiling;
        }
        TargetState state = targetState(targetId, ceiling);
        if (state == null) {
            return ceiling;
        }
        Bounds bounds = bounded(ceiling);
        GatewayAdaptiveLimitState shared = limitStore.get(
                targetId, bounds.initialLimit, bounds.minLimit, bounds.maxLimit);
        return clamp(shared.value(), bounds.minLimit, bounds.maxLimit);
    }

    @Scheduled(initialDelayString = "${gateway.adaptive.observation-interval:30s}",
            fixedRateString = "${gateway.adaptive.observation-interval:30s}")
    public void evaluate() {
        if (!isAdaptiveEnabled()) {
            return;
        }
        evaluateAt(clock.millis());
    }

    /** Visible for deterministic tests; production calls {@link #evaluate()}. */
    public void evaluateNow() {
        if (isAdaptiveEnabled()) {
            evaluateAt(clock.millis());
        }
    }

    public void reset(long targetId) {
        targets.remove(targetId);
        limitStore.reset(targetId);
        synchronized (recentDecisions) {
            recentDecisions.removeIf(d -> d.targetId() == targetId);
        }
    }

    public GatewayAdaptiveStatusDto status() {
        List<GatewayAdaptiveStatusDto.TargetStatus> snapshots = new ArrayList<>();
        for (Map.Entry<Long, TargetState> entry : targets.entrySet()) {
            TargetState state = entry.getValue();
            Bounds bounds = bounded(state.configuredLimit);
            GatewayAdaptiveLimitState shared = limitStore.get(
                    entry.getKey(), bounds.initialLimit, bounds.minLimit, bounds.maxLimit);
            snapshots.add(new GatewayAdaptiveStatusDto.TargetStatus(
                    entry.getKey(),
                    state.configuredLimit,
                    clamp(shared.value(), bounds.minLimit, bounds.maxLimit),
                    state.pendingRequests.get(),
                    state.lastObservedRate,
                    state.ewma.getSmoothed(),
                    state.trend.name(),
                    state.lastDecision.name(),
                    shared.consecutiveNormalWindows(),
                    shared.consecutiveGrowthWindows(),
                    shared.version(),
                    instantOrNull(state.lastEvaluatedEpochMillis),
                    instantOrNull(shared.lastChangedEpochMillis()),
                    instantOrNull(state.lastDecisionEpochMillis),
                    state.lastWindowRequests,
                    windowErrorRate(state),
                    windowRejectionRate(state),
                    state.lastAnomaly,
                    state.lastAnomalyScore,
                    state.lastAnomalyPrediction,
                    instantOrNull(state.lastAnomalyEvaluatedEpochMillis),
                    decisionLogStore == null
                            ? "Target " + entry.getKey()
                            : decisionLogStore.targetName(entry.getKey())));
        }
        snapshots.sort((left, right) -> Long.compare(left.targetId(), right.targetId()));
        List<GatewayAdaptiveDecision> decisions;
        synchronized (recentDecisions) {
            decisions = List.copyOf(recentDecisions);
        }
        return new GatewayAdaptiveStatusDto(
                properties.isEnabled(),
                properties.getMode().name(),
                properties.getEwmaAlpha(),
                properties.getObservationInterval().toSeconds(),
                properties.getCooldown().toSeconds(),
                properties.getMinLimit(),
                properties.getMaxLimit(),
                properties.getInitialLimit(),
                snapshots,
                decisions);
    }

    void evaluateAt(long nowMillis) {
        for (Map.Entry<Long, TargetState> entry : targets.entrySet()) {
            applyWindow(entry.getKey(), entry.getValue(), nowMillis);
        }
    }

    private void applyWindow(long targetId, TargetState state, long nowMillis) {
        long pending = state.pendingRequests.getAndSet(0);
        state.lastWindowRequests = pending;
        state.lastWindowRejections = state.windowRejections.getAndSet(0);
        state.lastWindowErrors = state.windowErrors.getAndSet(0);
        long previousEvaluation = state.lastEvaluationMillis.getAndSet(nowMillis);
        long elapsedMillis = nowMillis - previousEvaluation;
        long nominalMillis = Math.max(1L, properties.getObservationInterval().toMillis());
        if (elapsedMillis <= 0L) {
            elapsedMillis = nominalMillis;
        }
        double observedRate = pending * 1000.0 / (double) elapsedMillis;
        if (Double.isNaN(observedRate) || Double.isInfinite(observedRate) || observedRate < 0.0) {
            observedRate = 0.0;
        }

        synchronized (state) {
            boolean initialized = state.ewma.isInitialized();
            double previousEwma = state.ewma.getSmoothed();
            state.ewma.update(observedRate);
            state.lastObservedRate = observedRate;
            state.lastEvaluatedEpochMillis = nowMillis;
            state.trend = trend(initialized, observedRate, previousEwma);
            if (!initialized) {
                state.lastDecision = Decision.KEEP_LIMIT;
                state.lastDecisionEpochMillis = nowMillis;
                return;
            }

            Bounds bounds = bounded(state.configuredLimit);
            GatewayAdaptiveLimitState shared = limitStore.get(
                    targetId, bounds.initialLimit, bounds.minLimit, bounds.maxLimit);
            int current = clamp(shared.value(), bounds.minLimit, bounds.maxLimit);
            int normalWindows = shared.consecutiveNormalWindows();
            int growthWindows = shared.consecutiveGrowthWindows();
            long lastChanged = shared.lastChangedEpochMillis();
            boolean cooldownElapsed = lastChanged <= 0L
                    || nowMillis - lastChanged >= properties.getCooldown().toMillis();

            int nextLimit = current;
            int nextNormal = normalWindows;
            int nextGrowth = growthWindows;
            long nextChanged = lastChanged;
            String reason;

            if (isSpike(observedRate, previousEwma)) {
                nextNormal = 0;
                nextGrowth = 0;
                double rejectionRate = windowRejectionRate(state);
                double errorRate = windowErrorRate(state);
                boolean legitimateLowErrorBurst = observedRate <= 8.0
                        && errorRate <= 0.05
                        && rejectionRate <= 0.10
                        && !state.lastAnomaly;
                if (legitimateLowErrorBurst) {
                    reason = observedRate <= 1.0
                            ? "Normal traffic within safe range; keeping limit"
                            : "Legit burst (low errors/rejections); keeping limit";
                } else if (!cooldownElapsed) {
                    reason = "Spike/flood traffic detected but cooldown is active";
                } else {
                    int decrease = decreaseAmount(current);
                    int decreased = Math.max(bounds.minLimit, current - decrease);
                    if (decreased != current) {
                        nextLimit = decreased;
                        nextChanged = nowMillis;
                        reason = "Spike/flood traffic: observed RPS exceeded EWMA spike threshold";
                    } else {
                        reason = "Spike/flood traffic detected but limit already at minimum bound";
                    }
                }
            } else if (pending == 0L) {
                nextNormal = 0;
                nextGrowth = 0;
                if (!cooldownElapsed) {
                    reason = "Idle window but cooldown is active";
                } else if (current != bounds.initialLimit) {
                    int recovered = current > bounds.initialLimit
                            ? Math.max(bounds.initialLimit,
                                    current - properties.getIncreaseStep())
                            : Math.min(bounds.initialLimit,
                                    current + properties.getIncreaseStep());
                    if (recovered != current) {
                        nextLimit = recovered;
                        nextChanged = nowMillis;
                        reason = "Idle window: limit returns toward initial limit";
                    } else {
                        reason = "Idle window: limit already at initial limit";
                    }
                } else {
                    reason = "Idle window: no limit increase";
                }
            } else if (isCalm(observedRate, previousEwma)) {
                long requiredRequests = Math.max(1L,
                        (long) Math.ceil(current * MEANINGFUL_UTILISATION_RATIO));
                boolean meaningfulUtilisation = observedRate >= MIN_REAL_TRAFFIC_RATE_PER_SECOND
                        && pending >= requiredRequests;
                nextNormal = meaningfulUtilisation ? normalWindows + 1 : 0;
                nextGrowth = 0;
                if (!meaningfulUtilisation) {
                    reason = "Calm traffic below meaningful utilisation threshold; keeping limit";
                } else if (nextNormal < properties.getRecoveryWindows()) {
                    reason = "Calm traffic observed; waiting for sustained recovery windows";
                } else if (!cooldownElapsed) {
                    reason = "Calm traffic sustained but cooldown is active";
                } else {
                    int increased = Math.min(bounds.maxLimit, current + properties.getIncreaseStep());
                    if (increased != current) {
                        nextLimit = increased;
                        nextNormal = 0;
                        nextChanged = nowMillis;
                        reason = "Sustained calm traffic: observed RPS below EWMA calm threshold";
                    } else {
                        reason = "Calm traffic sustained but limit already at maximum bound";
                    }
                }
            } else {
                nextNormal = 0;
                nextGrowth = 0;
                reason = "Traffic stable within EWMA thresholds";
            }

            GatewayAdaptiveLimitState desired = new GatewayAdaptiveLimitState(
                    clamp(nextLimit, bounds.minLimit, bounds.maxLimit),
                    shared.version(),
                    nextNormal,
                    nextGrowth,
                    nextChanged);
            GatewayAdaptiveLimitState updated = limitStore.update(
                    targetId, shared.version(), desired, bounds.minLimit, bounds.maxLimit);
            Decision applied = updated.value() < current ? Decision.DECREASE_LIMIT
                    : updated.value() > current ? Decision.INCREASE_LIMIT
                    : Decision.KEEP_LIMIT;
            state.lastDecision = applied;
            state.lastDecisionEpochMillis = nowMillis;
            recordDecision(targetId, state, current, updated.value(), applied.name(),
                    observedRate, state.ewma.getSmoothed(), windowErrorRate(state),
                    windowRejectionRate(state), state.trend.name(),
                    instantOrNull(nowMillis), reason);
            if (applied != Decision.KEEP_LIMIT) {
                log.debug("Gateway adaptive limit for target {} changed {} -> {} ({})",
                        targetId, current, updated.value(), applied);
            }
        }
    }

    /**
     * Records the outcome of a forwarded request so the per-target error rate
     * fed to the anomaly detector is derived from real upstream responses.
     */
    public void recordOutcome(long targetId, boolean error) {
        if (!error || !isAdaptiveEnabled()) {
            return;
        }
        TargetState state = targets.get(targetId);
        if (state != null) {
            state.windowErrors.incrementAndGet();
        }
    }

    /** Stores the latest Isolation Forest assessment for dashboard and telemetry. */
    public void recordAnomalyAssessment(long targetId, boolean anomaly, Double score, String prediction) {
        TargetState state = targets.get(targetId);
        if (state == null) {
            return;
        }
        state.lastAnomaly = anomaly;
        state.lastAnomalyScore = score;
        state.lastAnomalyPrediction = prediction;
        state.lastAnomalyEvaluatedEpochMillis = clock.millis();
    }

    public GatewayAnomalySnapshot anomalySnapshot(long targetId) {
        TargetState state = targets.get(targetId);
        if (state == null || state.lastAnomalyEvaluatedEpochMillis <= 0L) {
            return GatewayAnomalySnapshot.unavailable();
        }
        return new GatewayAnomalySnapshot(true, state.lastAnomaly, state.lastAnomalyScore,
                state.lastAnomalyPrediction, instantOrNull(state.lastAnomalyEvaluatedEpochMillis));
    }

    /**
     * Applies a limit reduction because the Isolation Forest flagged the latest
     * observation window as anomalous. The reduction respects the configured
     * bounds and cooldown and is published through the same CAS-backed shared
     * store as the EWMA controller, so it affects subsequent real requests.
     */
    public boolean applyAnomalyDecrease(long targetId, double score, String reason) {
        if (!isAdaptiveEnabled()) {
            return false;
        }
        TargetState state = targets.get(targetId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            Bounds bounds = bounded(state.configuredLimit);
            GatewayAdaptiveLimitState shared = limitStore.get(
                    targetId, bounds.initialLimit, bounds.minLimit, bounds.maxLimit);
            int current = clamp(shared.value(), bounds.minLimit, bounds.maxLimit);
            long nowMillis = clock.millis();
            boolean cooldownElapsed = shared.lastChangedEpochMillis() <= 0L
                    || nowMillis - shared.lastChangedEpochMillis() >= properties.getCooldown().toMillis();
            if (!cooldownElapsed) {
                return false;
            }
            int decreased = Math.max(bounds.minLimit, current - decreaseAmount(current));
            if (decreased == current) {
                return false;
            }
            GatewayAdaptiveLimitState desired = new GatewayAdaptiveLimitState(
                    decreased, shared.version(), 0, 0, nowMillis);
            GatewayAdaptiveLimitState updated = limitStore.update(
                    targetId, shared.version(), desired, bounds.minLimit, bounds.maxLimit);
            if (updated.value() < current) {
                state.lastDecision = Decision.DECREASE_LIMIT;
                state.lastDecisionEpochMillis = nowMillis;
                recordDecision(targetId, state, current, updated.value(),
                        Decision.DECREASE_LIMIT.name(), state.lastObservedRate,
                        state.ewma.getSmoothed(), windowErrorRate(state),
                        windowRejectionRate(state), "ANOMALY",
                        instantOrNull(nowMillis), reason, score);
                log.info("Gateway ML anomaly reduced limit for target {} {} -> {} (score={})",
                        targetId, current, updated.value(), score);
                return true;
            }
            return false;
        }
    }

    private static double windowErrorRate(TargetState state) {
        long forwarded = state.lastWindowRequests - state.lastWindowRejections;
        if (forwarded <= 0L) {
            return 0.0;
        }
        double rate = state.lastWindowErrors / (double) forwarded;
        return Math.max(0.0, Math.min(1.0, rate));
    }

    private static double windowRejectionRate(TargetState state) {
        long requests = state.lastWindowRequests;
        if (requests <= 0L) {
            return 0.0;
        }
        double rate = state.lastWindowRejections / (double) requests;
        return Math.max(0.0, Math.min(1.0, rate));
    }

    private boolean isAdaptiveEnabled() {
        return properties.isEnabled() && properties.getMode() == GatewayAdaptiveProperties.Mode.ADAPTIVE;
    }

    private void recordDecision(long targetId, TargetState state, int previousLimit, int newLimit,
            String decisionName, double currentRps, double ewmaRps, double errorRate,
            double rejectionRate, String trend, Instant timestamp, String reason) {
        recordDecision(targetId, state, previousLimit, newLimit, decisionName, currentRps,
                ewmaRps, errorRate, rejectionRate, trend, timestamp, reason, state.lastAnomalyScore);
    }

    private void recordDecision(long targetId, TargetState state, int previousLimit, int newLimit,
            String decisionName, double currentRps, double ewmaRps, double errorRate,
            double rejectionRate, String trend, Instant timestamp, String reason, Double mlScore) {
        boolean anomalyTrend = "ANOMALY".equals(trend);
        String prediction = anomalyTrend ? "anomaly" : state.lastAnomalyPrediction;
        GatewayAdaptiveDecision decision = new GatewayAdaptiveDecision(targetId, previousLimit, newLimit,
                decisionName, currentRps, ewmaRps, mlScore, prediction,
                errorRate, rejectionRate, trend, timestamp, reason);
        synchronized (recentDecisions) {
            recentDecisions.addFirst(decision);
            while (recentDecisions.size() > 50) {
                recentDecisions.removeLast();
            }
        }
        if (decisionLogStore != null && timestamp != null) {
            decisionLogStore.save(new GatewayDecisionLogEntry(
                    0L, timestamp, targetId, null, previousLimit, newLimit,
                    decisionName, reason, mlScore, prediction, ewmaRps,
                    currentRps, errorRate, rejectionRate));
        }
    }

    private Trend trend(boolean initialized, double observedRate, double previousEwma) {
        if (!initialized) {
            return Trend.INSUFFICIENT_DATA;
        }
        if (observedRate > previousEwma * properties.getSpikeRatioThreshold()) {
            return Trend.RISING;
        }
        if (observedRate < previousEwma * properties.getCalmRatioThreshold()) {
            return Trend.FALLING;
        }
        return Trend.STABLE;
    }

    private boolean isSpike(double observedRate, double previousEwma) {
        return observedRate > previousEwma * properties.getSpikeRatioThreshold();
    }

    private boolean isCalm(double observedRate, double previousEwma) {
        return observedRate <= previousEwma * properties.getCalmRatioThreshold();
    }

    private int decreaseAmount(int current) {
        int proportional = (int) Math.floor(current * properties.getDecreaseFactor());
        int capped = Math.min(properties.getDecreaseStep(), Math.max(1, proportional));
        return Math.max(1, capped);
    }

    private TargetState targetState(long targetId, int configuredLimit) {
        int ceiling = Math.max(1, configuredLimit);
        TargetState existing = targets.get(targetId);
        if (existing != null) {
            existing.configuredLimit = ceiling;
            return existing;
        }
        if (targets.size() >= properties.getMaxTrackedTargets()) {
            return null;
        }
        TargetState created = new TargetState(targetId, ceiling, clock.millis(), properties.getEwmaAlpha());
        TargetState raced = targets.putIfAbsent(targetId, created);
        if (raced != null) {
            raced.configuredLimit = ceiling;
            return raced;
        }
        return created;
    }

    private Bounds bounded(int configuredLimit) {
        int ceiling = Math.max(1, configuredLimit);
        int max = Math.max(ceiling, Math.max(1, properties.getMaxLimit()));
        int min = Math.min(Math.max(1, properties.getMinLimit()), max);
        int initial = clamp(Math.min(ceiling, properties.getInitialLimit()), min, max);
        return new Bounds(min, max, initial);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static Instant instantOrNull(long epochMillis) {
        return epochMillis <= 0L ? null : Instant.ofEpochMilli(epochMillis);
    }

    private record Bounds(int minLimit, int maxLimit, int initialLimit) {
    }

    private static final class TargetState {
        private final AtomicLong pendingRequests = new AtomicLong();
        private final AtomicLong windowRejections = new AtomicLong();
        private final AtomicLong windowErrors = new AtomicLong();
        private final AtomicLong lastEvaluationMillis;
        private final EwmaCalculator ewma;
        private volatile int configuredLimit;
        private volatile double lastObservedRate;
        private volatile long lastWindowRequests;
        private volatile long lastWindowRejections;
        private volatile long lastWindowErrors;
        private volatile Trend trend = Trend.INSUFFICIENT_DATA;
        private volatile Decision lastDecision = Decision.KEEP_LIMIT;
        private volatile long lastEvaluatedEpochMillis;
        private volatile long lastDecisionEpochMillis;
        private volatile boolean lastAnomaly;
        private volatile Double lastAnomalyScore;
        private volatile String lastAnomalyPrediction;
        private volatile long lastAnomalyEvaluatedEpochMillis;

        private TargetState(long targetId, int configuredLimit, long nowMillis, double alpha) {
            this.configuredLimit = configuredLimit;
            this.lastEvaluationMillis = new AtomicLong(nowMillis);
            this.ewma = new EwmaCalculator(alpha);
        }
    }
}
