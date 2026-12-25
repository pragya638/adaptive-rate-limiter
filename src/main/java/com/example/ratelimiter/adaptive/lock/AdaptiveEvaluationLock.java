package com.example.ratelimiter.adaptive.lock;

/**
 * Prevents more than one application instance from applying an adaptive limit
 * update for the same evaluation cycle.
 */
public interface AdaptiveEvaluationLock {

    /** Try to become the leader for this evaluation cycle. */
    boolean tryAcquire();

    /** Release the lock if this instance still owns it. */
    void release();

    /** Extend the lease while this instance is still the owner. */
    default boolean renew() {
        return true;
    }

    /** Monotonic fencing token assigned at acquisition; 0 when unused. */
    default long fence() {
        return 0L;
    }

    /** Whether this instance still owns the lease. */
    default boolean isValid() {
        return true;
    }
}
