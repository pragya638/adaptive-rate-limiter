package com.example.ratelimiter.api;

import java.util.Locale;

/** HTTP methods supported for target APIs. */
public enum TargetMethod {
    GET,
    HEAD,
    POST,
    PUT,
    PATCH,
    DELETE;

    /** Whether the method may carry a request body. */
    public boolean sendsBody() {
        return this == POST || this == PUT || this == PATCH || this == DELETE;
    }

    public static TargetMethod parse(String value) {
        if (value == null || value.isBlank()) {
            throw new InvalidTargetException("HTTP method is required.");
        }
        try {
            return TargetMethod.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new InvalidTargetException("Unsupported HTTP method: " + value);
        }
    }
}
