package com.example.ratelimiter.api;

public enum TrafficPattern {
    NORMAL,
    SUDDEN_SPIKE,
    BURST,
    ERRATIC,
    ABNORMAL,
    RECOVERY,
    // Legacy names kept for compatibility with existing stored runs/UI.
    GRADUAL_INCREASE,
    SUSTAINED_HIGH,
    ERROR_HEAVY
}
