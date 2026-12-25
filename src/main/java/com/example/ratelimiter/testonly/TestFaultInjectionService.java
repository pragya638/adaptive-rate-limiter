package com.example.ratelimiter.testonly;

import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.adaptive.integration.EvaluationFaultInjector;

/**
 * Test-only crash injection for independent-process reliability verification.
 * The profile and property are both required, so normal production execution
 * can never register or expose this hook.
 */
@Component
@Profile("test-faults")
@ConditionalOnProperty(name = "test-fault-injection.enabled", havingValue = "true")
public class TestFaultInjectionService implements EvaluationFaultInjector {

    private static final Logger log = LoggerFactory.getLogger(TestFaultInjectionService.class);

    public enum Mode {
        EVALUATION,
        BEFORE_ACK,
        AFTER_ACK
    }

    private final AtomicReference<Mode> armed = new AtomicReference<>();

    public Mode arm(Mode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("fault mode is required");
        }
        armed.set(mode);
        return mode;
    }

    public void disarm() {
        armed.set(null);
    }

    public String status() {
        Mode mode = armed.get();
        return mode == null ? "NONE" : mode.name();
    }

    @Override
    public void beforeEvaluation(long windowSequence) {
        trip(Mode.EVALUATION, "before evaluation", windowSequence);
    }

    @Override
    public void beforeAck(long windowSequence) {
        trip(Mode.BEFORE_ACK, "after evaluation but before queue acknowledgement", windowSequence);
    }

    @Override
    public void afterAck(long windowSequence) {
        trip(Mode.AFTER_ACK, "after queue acknowledgement but before status publication", windowSequence);
    }

    private void trip(Mode expected, String boundary, long windowSequence) {
        if (!armed.compareAndSet(expected, null)) {
            return;
        }
        log.error("TEST FAULT: halting process {} at window {}", boundary, windowSequence);
        Runtime.getRuntime().halt(42);
    }
}
