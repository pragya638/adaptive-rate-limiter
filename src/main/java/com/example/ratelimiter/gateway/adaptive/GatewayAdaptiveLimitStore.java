package com.example.ratelimiter.gateway.adaptive;

/**
 * Shared storage for gateway EWMA adaptive limits.
 *
 * <p>Implementations must keep reads side-effect free apart from safely
 * initialising a missing target, and must reject updates whose expected version
 * no longer matches the current state.
 */
public interface GatewayAdaptiveLimitStore {

    GatewayAdaptiveLimitState get(long targetId, int initialLimit, int minLimit, int maxLimit);

    GatewayAdaptiveLimitState update(long targetId, long expectedVersion,
            GatewayAdaptiveLimitState desired, int minLimit, int maxLimit);

    void reset(long targetId);
}
