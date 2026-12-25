package com.example.ratelimiter.adaptive;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.adaptive.store.AdaptiveLimitStore;
import com.example.ratelimiter.adaptive.store.InMemoryAdaptiveLimitStore;
import com.example.ratelimiter.adaptive.store.LimitState;

@Component
public class AdaptiveDecisionEngine {
    private final AdaptiveEngineProperties properties;
    private final Clock clock;
    private final AdaptiveLimitStore limitStore;

    public AdaptiveDecisionEngine() {
        this(defaultProperties(), Clock.systemUTC());
    }

    public AdaptiveDecisionEngine(AdaptiveEngineProperties properties) {
        this(properties, Clock.systemUTC());
    }

    public AdaptiveDecisionEngine(AdaptiveEngineProperties properties, Clock clock) {
        this(properties, clock, defaultLimitStore(properties));
    }

    @Autowired
    public AdaptiveDecisionEngine(AdaptiveEngineProperties properties, Clock clock, AdaptiveLimitStore limitStore) {
        if (properties == null) {
            throw new IllegalArgumentException("properties cannot be null");
        }
        this.properties = properties;
        this.properties.validate();
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.limitStore = Objects.requireNonNull(limitStore, "limitStore");
    }

    private static AdaptiveEngineProperties defaultProperties() {
        AdaptiveEngineProperties props = new AdaptiveEngineProperties();
        props.validate();
        return props;
    }

    private static AdaptiveLimitStore defaultLimitStore(AdaptiveEngineProperties properties) {
        if (properties == null) {
            throw new IllegalArgumentException("properties cannot be null");
        }
        properties.validate();
        return new InMemoryAdaptiveLimitStore(
                properties.getInitialLimit(), properties.getMinLimit(), properties.getMaxLimit());
    }

    public synchronized AdaptiveDecision evaluate(TrafficAssessment traffic, AnomalyAssessment anomaly) {
        return evaluate(traffic, anomaly, 0L, Long.MIN_VALUE);
    }

    public synchronized AdaptiveDecision evaluate(TrafficAssessment traffic, AnomalyAssessment anomaly,
            long fence, long windowSequence) {
        if (traffic == null) {
            traffic = TrafficAssessment.empty();
        }
        if (anomaly == null) {
            anomaly = AnomalyAssessment.unavailable();
        }

        LimitState observed = limitStore.getState();
        int baseLimit = clamp(observed.value());
        int normal = observed.consecutiveNormalWindows();
        int anomalous = observed.consecutiveAnomalousWindows();
        int growth = observed.consecutiveGrowthWindows();
        long sequence = windowSequence == Long.MIN_VALUE
                ? observed.lastProcessedWindowSequence() : windowSequence;

        if (windowSequence != Long.MIN_VALUE
                && windowSequence <= observed.lastProcessedWindowSequence()) {
            return keep(baseLimit, "WINDOW_ALREADY_PROCESSED",
                    "Window was already evaluated by another instance.", observed,
                    normal, anomalous, growth, observed.lastProcessedWindowSequence(), fence);
        }

        if (isIdleWindow(traffic)) {
            return keep(baseLimit, "NO_TRAFFIC",
                    "No traffic in the latest observation window - maintaining current limit.",
                    observed, 0, 0, 0, sequence, fence);
        }

        if (!anomaly.isAvailable()) {
            if (isHighErrorRate(traffic)) {
                return decrease(baseLimit, observed, normal, 0, 0, sequence, fence,
                        "HIGH_ERROR_NO_ANOMALY_INFO",
                        "High error rate detected; decreasing limit conservatively.");
            }
            // Without an anomaly signal we neither recover nor penalise the
            // limit; hold the recovery streak rather than resetting it.
            return keep(baseLimit, "ANOMALY_UNAVAILABLE_CONSERVATIVE_FALLBACK",
                    "Anomaly assessment unavailable - maintaining current limit (no increase).",
                    observed, normal, 0, 0, sequence, fence);
        }

        boolean candidate = anomaly.isAnomalous() && passesScoreGate(anomaly);
        if (candidate && properties.isAnomalyRequireCorroboration() && !isCorroborated(traffic)) {
            candidate = false;
        }
        anomalous = candidate ? anomalous + 1 : 0;

        if (candidate && anomalous >= properties.getAnomalyConfirmationWindows()) {
            return decrease(baseLimit, observed, 0, anomalous, 0, sequence, fence,
                    "ANOMALY_DETECTED",
                    "Confirmed anomalous traffic - decreasing limit gradually for safety.");
        }

        if (isHighErrorRate(traffic)) {
            return decrease(baseLimit, observed, 0, anomalous, 0, sequence, fence,
                    "HIGH_ERROR_RATE",
                    "High error rate observed - decreasing limit gradually.");
        }

        Double currentRate = traffic.getCurrentRequestRate();
        Double ewmaRate = traffic.getEwmaRequestRate();
        boolean rateAvailable = isUsableRate(currentRate) && isUsableRate(ewmaRate) && ewmaRate > 0.0;
        double ratio = rateAvailable ? currentRate / ewmaRate : 0.0;

        if (rateAvailable && ratio >= properties.getSpikeRatioThreshold()) {
            boolean corroborated = anomaly.isAnomalous() || isHighErrorRate(traffic);
            if (!properties.isSpikeRequiresCorroboration() || corroborated) {
                return decrease(baseLimit, observed, 0, anomalous, 0, sequence, fence,
                        "TRAFFIC_SPIKE",
                        "Sudden traffic spike detected - decreasing limit as a precaution.");
            }
            return keep(baseLimit, "TRAFFIC_SPIKE_UNCONFIRMED",
                    "Traffic burst without anomaly or error corroboration - maintaining current limit.",
                    observed, normal, anomalous, 0, sequence, fence);
        }

        if (candidate) {
            return keep(baseLimit, "ANOMALY_PENDING",
                    "Anomaly detected but not yet confirmed - monitoring before decreasing the limit.",
                    observed, normal, anomalous, growth, sequence, fence);
        }

        if (rateAvailable && ratio >= properties.getGrowthRatioThreshold()) {
            growth++;
            if (growth >= properties.getGrowthConfirmationWindows()) {
                return increase(baseLimit, observed, normal, anomalous, growth, sequence, fence,
                        properties.getIncreaseStep(), growthCeiling(), "SUSTAINED_GROWTH",
                        "Sustained traffic growth observed - increasing limit within bounds.");
            }
            return keep(baseLimit, "GROWTH_PENDING",
                    "Traffic growth observed but not yet sustained - monitoring before increasing the limit.",
                    observed, normal, anomalous, growth, sequence, fence);
        }

        normal++;
        if (baseLimit < properties.getInitialLimit()
                && normal >= properties.getRecoveryWindows()) {
            int proposed = (int) Math.min((long) properties.getInitialLimit(),
                    clamp((long) baseLimit + properties.getRecoveryStep()));
            if (proposed > baseLimit) {
                return finish(DecisionAction.INCREASE_LIMIT, baseLimit, proposed, "RECOVERY",
                        "Traffic has been normal for several windows - recovering the limit gradually.",
                        observed, normal, anomalous, 0, sequence, fence);
            }
        }

        return keep(baseLimit, "NORMAL_TRAFFIC", "Normal traffic patterns - maintaining current limit.",
                observed, normal, anomalous, 0, sequence, fence);
    }

    private AdaptiveDecision keep(int baseLimit, String reasonCode, String explanation,
            LimitState observed, int normal, int anomalous, int growth, long sequence, long fence) {
        return finish(DecisionAction.KEEP_LIMIT, baseLimit, null, reasonCode, explanation,
                observed, normal, anomalous, growth, sequence, fence);
    }

    private AdaptiveDecision decrease(int baseLimit, LimitState observed,
            int normal, int anomalous, int growth, long sequence, long fence,
            String reasonCode, String explanation) {
        int proposed = clamp((long) baseLimit - calculateDecrease(baseLimit));
        if (proposed == baseLimit) {
            return keep(baseLimit, "AT_MIN_LIMIT",
                    "Limit is already at the configured minimum.", observed,
                    normal, anomalous, growth, sequence, fence);
        }
        return finish(DecisionAction.DECREASE_LIMIT, baseLimit, proposed, reasonCode, explanation,
                observed, normal, anomalous, growth, sequence, fence);
    }

    private AdaptiveDecision increase(int baseLimit, LimitState observed,
            int normal, int anomalous, int growth, long sequence, long fence,
            int step, int ceiling, String reasonCode, String explanation) {
        int proposed = clampUpTo((long) baseLimit + step, ceiling);
        if (proposed == baseLimit) {
            return keep(baseLimit, "AT_MAX_LIMIT",
                    "Limit is already at the configured maximum.", observed,
                    normal, anomalous, growth, sequence, fence);
        }
        return finish(DecisionAction.INCREASE_LIMIT, baseLimit, proposed, reasonCode, explanation,
                observed, normal, anomalous, growth, sequence, fence);
    }

    private AdaptiveDecision finish(DecisionAction action, int baseLimit, Integer proposedLimit,
            String reasonCode, String explanation, LimitState observed,
            int normal, int anomalous, int growth, long sequence, long fence) {
        LimitState desired = observed.withCounters(normal, anomalous, growth, sequence);
        if (proposedLimit != null) {
            desired = desired.withValue(clamp(proposedLimit));
        }
        int applied = baseLimit;
        if (!sameDecisionState(desired, observed)) {
            LimitState result = limitStore.updateState(observed.version(), desired, fence);
            applied = clamp(result.value());
        }
        return new AdaptiveDecision(action, baseLimit, applied, reasonCode, explanation, Instant.now(clock));
    }

    private static boolean sameDecisionState(LimitState left, LimitState right) {
        return left.value() == right.value()
                && left.consecutiveNormalWindows() == right.consecutiveNormalWindows()
                && left.consecutiveAnomalousWindows() == right.consecutiveAnomalousWindows()
                && left.consecutiveGrowthWindows() == right.consecutiveGrowthWindows()
                && left.lastProcessedWindowSequence() == right.lastProcessedWindowSequence();
    }

    /**
     * Bounded decrease: the drop is the smaller of the configured step and the
     * configured fraction of the current limit, and never less than one. The
     * fraction is rounded down so a single decrease can never remove more than
     * the configured proportion (except the unavoidable minimum drop of one at
     * very small limits). This keeps small limits (for example 5) from
     * collapsing to the minimum after a single anomaly while still allowing
     * repeated anomalies to reduce the limit steadily.
     */
    private int calculateDecrease(int baseLimit) {
        int proportional = (int) Math.floor(baseLimit * properties.getDecreaseFraction());
        return Math.max(1, Math.min(properties.getDecreaseStep(), proportional));
    }

    private boolean isHighErrorRate(TrafficAssessment traffic) {
        Double errorRate = traffic.getEffectiveErrorRate();
        if (errorRate == null || Double.isNaN(errorRate) || Double.isInfinite(errorRate)) {
            return false;
        }
        return errorRate >= properties.getHighErrorRateThreshold();
    }

    /**
     * Whether an ML anomaly should count as a candidate. When a score
     * threshold is configured the score must meet it, but a missing or
     * non-finite score falls back to the boolean result rather than being
     * treated as either an anomaly or a clean window.
     */
    private boolean passesScoreGate(AnomalyAssessment anomaly) {
        Double threshold = properties.getAnomalyScoreThreshold();
        if (threshold == null) {
            return true;
        }
        Double score = anomaly.getAnomalyScore();
        if (score == null || Double.isNaN(score) || Double.isInfinite(score)) {
            return true;
        }
        return score >= threshold;
    }

    /**
     * Corroboration for an anomaly: either the error rate is already high or
     * the traffic trend is elevated. An increasing trend on its own is never
     * treated as proof of an attack; it only corroborates an existing anomaly
     * assessment.
     */
    private boolean isCorroborated(TrafficAssessment traffic) {
        if (isHighErrorRate(traffic)) {
            return true;
        }
        Double currentRate = traffic.getCurrentRequestRate();
        Double ewmaRate = traffic.getEwmaRequestRate();
        if (isUsableRate(currentRate) && isUsableRate(ewmaRate) && ewmaRate > 0.0) {
            return (currentRate / ewmaRate) >= properties.getGrowthRatioThreshold();
        }
        return false;
    }

    private boolean isUsableRate(Double rate) {
        return rate != null && !Double.isNaN(rate) && !Double.isInfinite(rate);
    }

    private boolean isIdleWindow(TrafficAssessment traffic) {
        Long windowCount = traffic.getWindowRequestCount();
        Double currentRate = traffic.getCurrentRequestRate();
        if (windowCount != null) {
            return windowCount == 0L && (currentRate == null || currentRate <= 0.0);
        }
        return currentRate != null && currentRate <= 0.0
                && (traffic.getTotalRequests() == null || traffic.getTotalRequests() == 0L);
    }

    private int growthCeiling() {
        Integer ceiling = properties.getGrowthCeiling();
        if (ceiling == null) {
            return properties.getMaxLimit();
        }
        return Math.min(ceiling, properties.getMaxLimit());
    }

    private int clamp(long value) {
        if (value < properties.getMinLimit()) {
            return properties.getMinLimit();
        }
        if (value > properties.getMaxLimit()) {
            return properties.getMaxLimit();
        }
        return (int) value;
    }

    private int clampUpTo(long value, int ceiling) {
        int lower = properties.getMinLimit();
        int upper = Math.min(ceiling, properties.getMaxLimit());
        if (upper < lower) {
            upper = lower;
        }
        if (value < lower) {
            return lower;
        }
        if (value > upper) {
            return upper;
        }
        return (int) value;
    }

    private int currentLimit() {
        return clamp(limitStore.getCurrentLimit());
    }

    public synchronized int getCurrentLimit() {
        return currentLimit();
    }

    public synchronized long getLastProcessedWindowSequence() {
        return limitStore.getState().lastProcessedWindowSequence();
    }

    public synchronized boolean isProcessedSequence(long windowSequence) {
        return limitStore.isProcessedSequence(windowSequence);
    }

    public synchronized void reset() {
        LimitState state = limitStore.getState();
        LimitState desired = state.withValue(clamp(properties.getInitialLimit()))
                .withCounters(0, 0, 0, Long.MIN_VALUE);
        limitStore.updateState(state.version(), desired, 0L);
    }
}
