package com.example.ratelimiter.gateway.telemetry;

/** Outcome classification for a single gateway request. */
public enum GatewayDecision {
    ALLOWED,
    REJECTED,
    ERROR
}
