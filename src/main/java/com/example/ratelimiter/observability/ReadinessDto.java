package com.example.ratelimiter.observability;

import java.time.Instant;

/** Response body for the readiness probe. */
public record ReadinessDto(
        String status,
        Instant checkedAt,
        String store,
        boolean adaptiveEnabled,
        Component application,
        Component redis,
        Component ml) {

    public record Component(
            String name,
            boolean required,
            boolean available,
            String status,
            String detail) {

        public static Component notRequired(String name, String detail) {
            return new Component(name, false, true, "not-required", detail);
        }

        public static Component available(String name, String detail) {
            return new Component(name, true, true, "available", detail);
        }

        public static Component unavailable(String name, String detail) {
            return new Component(name, true, false, "unavailable", detail);
        }
    }
}
