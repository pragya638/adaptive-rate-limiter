package com.example.ratelimiter.ratelimit.store;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import com.example.ratelimiter.api.TargetLimitConfig;
import com.example.ratelimiter.ratelimit.RateLimitDecision;

public class InMemoryTargetQuotaStore implements TargetQuotaStore {

    private final Clock clock;
    private final ConcurrentHashMap<String, LimitState> states = new ConcurrentHashMap<>();

    public InMemoryTargetQuotaStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public RateLimitDecision tryAcquire(long targetId, String clientKey, TargetLimitConfig config,
            int effectiveLimit) {
        int effective = Math.max(1, effectiveLimit);
        String key = stateKey(targetId, clientKey, config);
        LimitState state = states.computeIfAbsent(key, ignored -> createState(config));
        synchronized (state) {
            return state.tryAcquire(clock.millis(), effective);
        }
    }

    @Override
    public void reset(long targetId) {
        states.keySet().removeIf(key -> key.startsWith(targetId + "|"));
    }

    private LimitState createState(TargetLimitConfig config) {
        long now = clock.millis();
        return switch (config.algorithm()) {
            case TOKEN_BUCKET -> new TokenBucketState(config, now);
            case FIXED_WINDOW -> new FixedWindowState(config);
            case SLIDING_WINDOW -> new SlidingWindowState(config);
        };
    }

    private static String stateKey(long targetId, String clientKey, TargetLimitConfig config) {
        String safeClient = clientKey == null || clientKey.isBlank() ? DEFAULT_CLIENT_KEY : clientKey;
        return targetId + "|" + safeClient + "|" + config.signature();
    }

    private static long secondsUntil(long millis) {
        return Math.max(1L, (millis + 999L) / 1000L);
    }

    private interface LimitState {
        RateLimitDecision tryAcquire(long now, int maxRequests);
    }

    private static final class FixedWindowState implements LimitState {

        private final long windowMillis;
        private long windowStart = Long.MIN_VALUE;
        private int count;

        private FixedWindowState(TargetLimitConfig config) {
            this.windowMillis = config.windowMillis();
        }

        @Override
        public RateLimitDecision tryAcquire(long now, int maxRequests) {
            if (windowStart == Long.MIN_VALUE || now < windowStart
                    || now - windowStart >= windowMillis) {
                windowStart = now - (now % windowMillis);
                count = 0;
            }
            count++;
            boolean allowed = count <= maxRequests;
            int remaining = Math.max(0, maxRequests - count);
            long resetAfter = secondsUntil(windowStart + windowMillis - now);
            long retryAfter = allowed ? 0L : resetAfter;
            return new RateLimitDecision(allowed, maxRequests, remaining, retryAfter, false, false, resetAfter);
        }
    }

    private static final class SlidingWindowState implements LimitState {

        private final long windowMillis;
        private final Deque<Long> permits = new ArrayDeque<>();

        private SlidingWindowState(TargetLimitConfig config) {
            this.windowMillis = config.windowMillis();
        }

        @Override
        public RateLimitDecision tryAcquire(long now, int maxRequests) {
            long cutoff = now - windowMillis;
            while (!permits.isEmpty() && permits.peekFirst() <= cutoff) {
                permits.removeFirst();
            }
            boolean allowed = permits.size() < maxRequests;
            if (allowed) {
                permits.addLast(now);
            }
            int remaining = Math.max(0, maxRequests - permits.size());
            long resetAfter = permits.isEmpty()
                    ? secondsUntil(windowMillis)
                    : secondsUntil(permits.peekFirst() + windowMillis - now);
            long retryAfter = allowed ? 0L : resetAfter;
            return new RateLimitDecision(allowed, maxRequests, remaining, retryAfter, false, false, resetAfter);
        }
    }

    private static final class TokenBucketState implements LimitState {

        private final long windowMillis;
        private double tokens;
        private double lastCapacity;
        private long lastRefillMillis;

        private TokenBucketState(TargetLimitConfig config, long now) {
            this.windowMillis = config.windowMillis();
            this.lastCapacity = Math.max(1.0, config.maxRequests());
            this.tokens = lastCapacity;
            this.lastRefillMillis = now;
        }

        @Override
        public RateLimitDecision tryAcquire(long now, int maxRequests) {
            double capacity = Math.max(1.0, maxRequests);
            double refillPerMilli = (double) maxRequests / windowMillis;
            if (capacity > lastCapacity) {
                tokens += capacity - lastCapacity;
            }
            lastCapacity = capacity;
            if (now > lastRefillMillis) {
                tokens = Math.min(capacity, tokens + (now - lastRefillMillis) * refillPerMilli);
                lastRefillMillis = now;
            } else if (now < lastRefillMillis) {
                lastRefillMillis = now;
            }
            tokens = Math.min(tokens, capacity);

            boolean allowed = tokens >= 1.0 - 1.0e-9;
            if (allowed) {
                tokens = Math.max(0.0, tokens - 1.0);
            }
            int remaining = Math.max(0, (int) Math.floor(tokens));
            long retryAfter = allowed
                    ? 0L
                    : secondsUntil((long) Math.ceil((1.0 - tokens) / refillPerMilli));
            long resetAfter = secondsUntil((long) Math.ceil((capacity - tokens) / refillPerMilli));
            return new RateLimitDecision(allowed, maxRequests, remaining, retryAfter, false, false, resetAfter);
        }
    }
}
