package com.example.ratelimiter.api;

import java.time.Clock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Marks runs left in RUNNING state by a previous process as failed. In-flight
 * work cannot be resumed because its execution plan only exists in memory.
 */
@Component
public class TrafficRunRecovery implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TrafficRunRecovery.class);

    private final TrafficRunPersistence persistence;
    private final Clock clock;

    public TrafficRunRecovery(TrafficRunPersistence persistence, Clock clock) {
        this.persistence = persistence;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        int recovered = persistence.failStaleRunning(
                clock.instant(),
                "Traffic run was interrupted by a backend restart.");
        if (recovered > 0) {
            log.warn("Marked {} interrupted traffic run(s) as failed.", recovered);
        }
    }
}
