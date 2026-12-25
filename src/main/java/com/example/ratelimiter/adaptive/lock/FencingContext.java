package com.example.ratelimiter.adaptive.lock;

/**
 * Carries the current leader's fencing token on the evaluation thread so the
 * shared limit store can reject writes from a stale leader.
 */
public final class FencingContext {

    private static final ThreadLocal<Long> CURRENT_FENCE = ThreadLocal.withInitial(() -> 0L);

    private FencingContext() {
    }

    public static long currentFence() {
        return CURRENT_FENCE.get();
    }

    public static void set(long fence) {
        CURRENT_FENCE.set(fence);
    }

    public static void clear() {
        CURRENT_FENCE.set(0L);
    }
}
