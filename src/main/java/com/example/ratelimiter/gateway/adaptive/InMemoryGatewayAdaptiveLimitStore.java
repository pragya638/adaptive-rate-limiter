package com.example.ratelimiter.gateway.adaptive;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-process gateway adaptive limit storage used when Redis is disabled.
 */
public class InMemoryGatewayAdaptiveLimitStore implements GatewayAdaptiveLimitStore {

    private final ConcurrentHashMap<Long, GatewayAdaptiveLimitState> states = new ConcurrentHashMap<>();

    @Override
    public GatewayAdaptiveLimitState get(long targetId, int initialLimit, int minLimit, int maxLimit) {
        return states.computeIfAbsent(targetId,
                ignored -> new GatewayAdaptiveLimitState(clamp(initialLimit, minLimit, maxLimit), 0L));
    }

    @Override
    public GatewayAdaptiveLimitState update(long targetId, long expectedVersion,
            GatewayAdaptiveLimitState desired, int minLimit, int maxLimit) {
        if (desired == null) {
            throw new IllegalArgumentException("desired state is required");
        }
        return states.compute(targetId, (ignored, current) -> {
            GatewayAdaptiveLimitState base = current == null
                    ? new GatewayAdaptiveLimitState(clamp(desired.value(), minLimit, maxLimit), 0L)
                    : current;
            if (base.version() != expectedVersion) {
                return base;
            }
            return new GatewayAdaptiveLimitState(
                    clamp(desired.value(), minLimit, maxLimit),
                    base.version() + 1,
                    Math.max(0, desired.consecutiveNormalWindows()),
                    Math.max(0, desired.consecutiveGrowthWindows()),
                    desired.lastChangedEpochMillis());
        });
    }

    @Override
    public void reset(long targetId) {
        states.remove(targetId);
    }

    private static int clamp(int value, int minLimit, int maxLimit) {
        return Math.max(minLimit, Math.min(maxLimit, value));
    }
}
