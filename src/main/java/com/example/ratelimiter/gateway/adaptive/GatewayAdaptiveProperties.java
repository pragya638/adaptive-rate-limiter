package com.example.ratelimiter.gateway.adaptive;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Configuration for the gateway-specific adaptive limiter.
 *
 * <p>The EWMA trend controller keeps the effective limit inside the configured
 * safety envelope, starting from each target's configured limit and allowed to
 * rise up to {@code max-limit}. When {@code ml-enabled} is set, each completed observation window is
 * additionally scored by the shared Isolation Forest ML service, and a positive
 * anomaly classification can reduce the effective limit through the same
 * CAS-backed store. With ML disabled the controller behaves exactly as before.
 */
@Validated
@ConfigurationProperties(prefix = "gateway.adaptive")
public class GatewayAdaptiveProperties {

    public enum Mode {
        STATIC,
        ADAPTIVE
    }

    private boolean enabled = false;
    private Mode mode = Mode.ADAPTIVE;

    /**
     * When true (and the controller is enabled in ADAPTIVE mode), each completed
     * observation window is also scored by the Isolation Forest ML service. A
     * positive anomaly classification reduces the target's effective limit even
     * if the EWMA spike rule did not fire.
     */
    private boolean mlEnabled = false;

    @DecimalMin(value = "0.0", inclusive = false)
    @DecimalMax("1.0")
    private double ewmaAlpha = 0.3;

    @NotNull
    private Duration observationInterval = Duration.ofSeconds(30);

    @NotNull
    private Duration cooldown = Duration.ofSeconds(10);

    @NotNull
    @Min(1)
    private Integer minLimit = 1;

    @NotNull
    @Min(1)
    private Integer maxLimit = 1000;

    @NotNull
    @Min(1)
    private Integer initialLimit = 5;

    @NotNull
    @Min(1)
    @Max(1_000_000)
    private Integer increaseStep = 1;

    @NotNull
    @Min(1)
    @Max(1_000_000)
    private Integer decreaseStep = 10;

    @DecimalMin(value = "0.0", inclusive = false)
    @DecimalMax("1.0")
    private double decreaseFactor = 0.2;

    @DecimalMin("1.0")
    private double spikeRatioThreshold = 1.5;

    @DecimalMin(value = "0.0", inclusive = false)
    @DecimalMax("1.0")
    private double calmRatioThreshold = 0.75;

    @NotNull
    @Min(1)
    private Integer recoveryWindows = 3;

    @NotNull
    @Min(1)
    private Integer maxTrackedTargets = 10_000;

    public void validate() {
        if (mode == null) {
            throw new IllegalArgumentException("gateway.adaptive.mode must be STATIC or ADAPTIVE");
        }
        if (minLimit > maxLimit) {
            throw new IllegalArgumentException("gateway.adaptive.min-limit must be <= gateway.adaptive.max-limit");
        }
        if (initialLimit < minLimit || initialLimit > maxLimit) {
            throw new IllegalArgumentException(
                    "gateway.adaptive.initial-limit must be between gateway.adaptive.min-limit and max-limit");
        }
        if (observationInterval == null || observationInterval.isZero() || observationInterval.isNegative()) {
            throw new IllegalArgumentException("gateway.adaptive.observation-interval must be positive");
        }
        if (cooldown == null || cooldown.isNegative()) {
            throw new IllegalArgumentException("gateway.adaptive.cooldown must not be negative");
        }
        if (spikeRatioThreshold < 1.0) {
            throw new IllegalArgumentException("gateway.adaptive.spike-ratio-threshold must be >= 1.0");
        }
        if (calmRatioThreshold <= 0.0 || calmRatioThreshold > 1.0) {
            throw new IllegalArgumentException("gateway.adaptive.calm-ratio-threshold must be in (0, 1]");
        }
        if (decreaseFactor <= 0.0 || decreaseFactor > 1.0) {
            throw new IllegalArgumentException("gateway.adaptive.decrease-factor must be in (0, 1]");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Mode getMode() {
        return mode;
    }

    public void setMode(Mode mode) {
        this.mode = mode;
    }

    public boolean isMlEnabled() {
        return mlEnabled;
    }

    public void setMlEnabled(boolean mlEnabled) {
        this.mlEnabled = mlEnabled;
    }

    public double getEwmaAlpha() {
        return ewmaAlpha;
    }

    public void setEwmaAlpha(double ewmaAlpha) {
        this.ewmaAlpha = ewmaAlpha;
    }

    public Duration getObservationInterval() {
        return observationInterval;
    }

    public void setObservationInterval(Duration observationInterval) {
        this.observationInterval = observationInterval;
    }

    public Duration getCooldown() {
        return cooldown;
    }

    public void setCooldown(Duration cooldown) {
        this.cooldown = cooldown;
    }

    public Integer getMinLimit() {
        return minLimit;
    }

    public void setMinLimit(Integer minLimit) {
        this.minLimit = minLimit;
    }

    public Integer getMaxLimit() {
        return maxLimit;
    }

    public void setMaxLimit(Integer maxLimit) {
        this.maxLimit = maxLimit;
    }

    public Integer getInitialLimit() {
        return initialLimit;
    }

    public void setInitialLimit(Integer initialLimit) {
        this.initialLimit = initialLimit;
    }

    public Integer getIncreaseStep() {
        return increaseStep;
    }

    public void setIncreaseStep(Integer increaseStep) {
        this.increaseStep = increaseStep;
    }

    public Integer getDecreaseStep() {
        return decreaseStep;
    }

    public void setDecreaseStep(Integer decreaseStep) {
        this.decreaseStep = decreaseStep;
    }

    public double getDecreaseFactor() {
        return decreaseFactor;
    }

    public void setDecreaseFactor(double decreaseFactor) {
        this.decreaseFactor = decreaseFactor;
    }

    public double getSpikeRatioThreshold() {
        return spikeRatioThreshold;
    }

    public void setSpikeRatioThreshold(double spikeRatioThreshold) {
        this.spikeRatioThreshold = spikeRatioThreshold;
    }

    public double getCalmRatioThreshold() {
        return calmRatioThreshold;
    }

    public void setCalmRatioThreshold(double calmRatioThreshold) {
        this.calmRatioThreshold = calmRatioThreshold;
    }

    public Integer getRecoveryWindows() {
        return recoveryWindows;
    }

    public void setRecoveryWindows(Integer recoveryWindows) {
        this.recoveryWindows = recoveryWindows;
    }

    public Integer getMaxTrackedTargets() {
        return maxTrackedTargets;
    }

    public void setMaxTrackedTargets(Integer maxTrackedTargets) {
        this.maxTrackedTargets = maxTrackedTargets;
    }
}
