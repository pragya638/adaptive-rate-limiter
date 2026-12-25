package com.example.ratelimiter.api;

import java.util.Locale;

/** Static rate-limit algorithms available per registered target. */
public enum TargetLimitAlgorithm {
    TOKEN_BUCKET,
    FIXED_WINDOW,
    SLIDING_WINDOW;

    public static TargetLimitAlgorithm parse(String value) {
        if (value == null || value.isBlank()) {
            throw new InvalidTargetException("Rate-limit algorithm is required.");
        }
        try {
            return TargetLimitAlgorithm.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new InvalidTargetException("Unsupported rate-limit algorithm: " + value);
        }
    }
}
