package com.example.ratelimiter.history;

/** Series stored in the durable dashboard history table. */
public enum DashboardHistoryKind {
    TRAFFIC,
    ANOMALY,
    DECISION,
    LIMIT
}
