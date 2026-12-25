package com.example.ratelimiter.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Deterministic schedule planner for replay profiles. Produces bounded delays
 * (ms since run start) for each request index; the executor is responsible for
 * sleeping/cancellation.
 */
final class TrafficProfileScheduler {

    private final TrafficPattern pattern;
    private final int requestCount;
    private final int baseIntervalMillis;
    private final int minIntervalMillis;
    private final int maxIntervalMillis;
    private final long seed;
    private final List<Integer> delaysMs;

    TrafficProfileScheduler(TrafficPattern pattern, int requestCount, int baseIntervalMillis,
            int minIntervalMillis, int maxIntervalMillis, Long seed) {
        this.pattern = pattern == null ? TrafficPattern.NORMAL : pattern;
        this.requestCount = Math.max(1, requestCount);
        this.baseIntervalMillis = clamp(baseIntervalMillis, minIntervalMillis, maxIntervalMillis);
        this.minIntervalMillis = Math.max(1, minIntervalMillis);
        this.maxIntervalMillis = Math.max(this.minIntervalMillis, maxIntervalMillis);
        this.seed = seed == null ? 0L : seed;
        this.delaysMs = build();
    }

    int delayFor(int oneBasedIndex) {
        int idx = Math.max(1, Math.min(requestCount, oneBasedIndex)) - 1;
        return delaysMs.get(idx);
    }

    List<Integer> delaysMs() {
        return List.copyOf(delaysMs);
    }

    long seed() {
        return seed;
    }

    private List<Integer> build() {
        List<Integer> delays = new ArrayList<>(requestCount);
        Random random = new Random(seed);
        for (int i = 1; i <= requestCount; i++) {
            delays.add(clamp(computeDelay(i, random), 0, maxIntervalMillis));
        }
        delays.set(0, 0);
        // Ensure profile never exceeds duration safety when duration is used by caller;
        // delays are already bounded per-step. No busy loop / no unbounded growth.
        return delays;
    }

    private int computeDelay(int i, Random random) {
        return switch (pattern) {
            case NORMAL, GRADUAL_INCREASE -> baseIntervalMillis;
            case SUDDEN_SPIKE -> {
                int normalCount = Math.max(1, requestCount / 3);
                yield i <= normalCount ? baseIntervalMillis : Math.max(minIntervalMillis, baseIntervalMillis / 4);
            }
            case BURST -> {
                int cycle = Math.max(6, requestCount / 4);
                int pos = (i - 1) % cycle;
                int burstSize = Math.max(2, cycle / 3);
                yield pos < burstSize ? Math.max(minIntervalMillis, baseIntervalMillis / 5) : baseIntervalMillis;
            }
            case ERRATIC -> {
                int min = Math.max(minIntervalMillis, baseIntervalMillis / 5);
                int max = Math.min(maxIntervalMillis, Math.max(min, baseIntervalMillis * 2));
                yield min + random.nextInt((max - min) + 1);
            }
            case ABNORMAL -> Math.max(minIntervalMillis, baseIntervalMillis / 3);
            case SUSTAINED_HIGH -> Math.max(minIntervalMillis, baseIntervalMillis / 2);
            case RECOVERY -> {
                double progress = requestCount <= 1 ? 1.0 : (double) (i - 1) / (double) (requestCount - 1);
                int fast = Math.max(minIntervalMillis, baseIntervalMillis / 3);
                int slow = Math.min(maxIntervalMillis, Math.max(fast, baseIntervalMillis));
                yield (int) Math.round(fast + ((slow - fast) * progress));
            }
            case ERROR_HEAVY -> baseIntervalMillis;
        };
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
