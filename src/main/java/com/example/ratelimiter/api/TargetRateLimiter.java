package com.example.ratelimiter.api;

import java.time.Clock;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.ratelimit.RateLimitDecision;
import com.example.ratelimiter.ratelimit.store.InMemoryTargetQuotaStore;
import com.example.ratelimiter.ratelimit.store.TargetQuotaStore;

/**
 * Static limiters scoped to a registered target.
 *
 * <p>Each distinct target/configuration/client pair owns its own state. The
 * backing store is selected by {@code rate-limit.store}; Redis mode shares the
 * quota across gateway instances.
 */
@Component
public class TargetRateLimiter {

    private final TargetQuotaStore store;

    public TargetRateLimiter(Clock clock) {
        this(new InMemoryTargetQuotaStore(clock));
    }

    @Autowired
    public TargetRateLimiter(TargetQuotaStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public RateLimitDecision tryAcquire(long targetId, TargetLimitConfig config) {
        return tryAcquire(targetId, TargetQuotaStore.DEFAULT_CLIENT_KEY, config);
    }

    /**
     * Consumes one permit for a specific client of a target. Each client gets an
     * independent budget so one abusive caller cannot exhaust another caller's
     * quota. The administrative traffic runner uses the default client key.
     */
    public RateLimitDecision tryAcquire(long targetId, String clientKey, TargetLimitConfig config) {
        return tryAcquire(targetId, clientKey, config, config.maxRequests());
    }

    /**
     * Consumes one permit using an effective limit that may be lower or higher
     * than the target's configured maximum (for example an EWMA adaptive limit).
     * The effective limit is capped by the configured maximum and applied
     * without recreating the target/client budget state.
     */
    public RateLimitDecision tryAcquire(long targetId, String clientKey, TargetLimitConfig config,
            int effectiveMaxRequests) {
        return store.tryAcquire(targetId, clientKey, config, effectiveMaxRequests);
    }

    /** Drops all state for a target; used when the target is deleted. */
    public void reset(long targetId) {
        store.reset(targetId);
    }
}
