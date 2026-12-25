package com.example.ratelimiter.adaptive.integration;

/**
 * Optional test-only hook for deterministic evaluation boundary failures.
 * Production does not register an implementation; the default is a no-op.
 */
public interface EvaluationFaultInjector {

    EvaluationFaultInjector NONE = new EvaluationFaultInjector() {
    };

    default void beforeEvaluation(long windowSequence) {
    }

    default void beforeAck(long windowSequence) {
    }

    default void afterAck(long windowSequence) {
    }
}
