package com.example.ratelimiter.gateway.adaptive;

/**
 * Shared state for one gateway target's EWMA adaptive limit.
 *
 * <p>The version is used for compare-and-set updates so multiple application
 * instances cannot silently overwrite a newer decision.
 */
public record GatewayAdaptiveLimitState(
        int value,
        long version,
        int consecutiveNormalWindows,
        int consecutiveGrowthWindows,
        long lastChangedEpochMillis) {

    public GatewayAdaptiveLimitState {
        if (value < 1) {
            throw new IllegalArgumentException("value must be >= 1");
        }
        if (version < 0) {
            throw new IllegalArgumentException("version must be >= 0");
        }
        if (consecutiveNormalWindows < 0 || consecutiveGrowthWindows < 0) {
            throw new IllegalArgumentException("window counters must be >= 0");
        }
    }

    public GatewayAdaptiveLimitState(int value, long version) {
        this(value, version, 0, 0, 0L);
    }

    public GatewayAdaptiveLimitState withValue(int newValue, long changedAtEpochMillis) {
        return new GatewayAdaptiveLimitState(newValue, version, consecutiveNormalWindows,
                consecutiveGrowthWindows, changedAtEpochMillis);
    }

    public GatewayAdaptiveLimitState withCounters(int normal, int growth) {
        return new GatewayAdaptiveLimitState(value, version, normal, growth, lastChangedEpochMillis);
    }

    public GatewayAdaptiveLimitState withVersion(long newVersion) {
        return new GatewayAdaptiveLimitState(value, newVersion, consecutiveNormalWindows,
                consecutiveGrowthWindows, lastChangedEpochMillis);
    }
}
