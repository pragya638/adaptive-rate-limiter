package com.example.ratelimiter.api;

/**
 * Thrown when a target URL is malformed or would reach a destination that is
 * blocked by the SSRF guard.
 */
public class InvalidTargetException extends RuntimeException {

    public InvalidTargetException(String message) {
        super(message);
    }

    public InvalidTargetException(String message, Throwable cause) {
        super(message, cause);
    }
}
