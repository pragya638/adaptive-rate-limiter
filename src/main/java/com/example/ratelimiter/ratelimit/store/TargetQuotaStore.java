package com.example.ratelimiter.ratelimit.store;

import com.example.ratelimiter.api.TargetLimitConfig;
import com.example.ratelimiter.ratelimit.RateLimitDecision;

public interface TargetQuotaStore {

    String DEFAULT_CLIENT_KEY = "_platform_runner";

    RateLimitDecision tryAcquire(long targetId, String clientKey, TargetLimitConfig config, int effectiveLimit);

    void reset(long targetId);
}
