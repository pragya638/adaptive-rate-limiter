package com.example.ratelimiter.history;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * Configuration for the bounded dashboard history.
 *
 * <p>The limit applies independently to traffic windows, anomaly assessments,
 * adaptive decisions, and limit observations. The production store persists
 * these series in the shared relational database so they survive restarts;
 * focused unit tests use the in-memory implementation.
 */
@Validated
@ConfigurationProperties(prefix = "dashboard-history")
public class DashboardHistoryProperties {

    @Min(1)
    @Max(10_000)
    private int maxRecords = 120;

    public int getMaxRecords() {
        return maxRecords;
    }

    public void setMaxRecords(int maxRecords) {
        this.maxRecords = maxRecords;
    }
}
