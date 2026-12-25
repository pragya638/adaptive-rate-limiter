package com.example.ratelimiter.history;

import java.util.List;

import com.example.ratelimiter.history.DashboardHistoryDto.AnomalyRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.DecisionRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.LimitRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.TrafficRecord;

/**
 * Bounded storage for dashboard-facing observations.
 *
 * <p>Each series keeps only its newest records in ascending window-sequence
 * order. Duplicate or older sequences are ignored so retries and late listeners
 * cannot corrupt the timeline.
 */
public interface DashboardHistoryStore {

    void recordTraffic(TrafficRecord record);

    void recordEvaluation(AnomalyRecord anomaly, DecisionRecord decision, LimitRecord limit);

    default void recordAnomaly(AnomalyRecord anomaly) {
        throw new UnsupportedOperationException("recordAnomaly not implemented");
    }

    Snapshot snapshot();

    /**
     * Highest window sequence currently retained. Monitoring uses this as a
     * startup floor so a restart with persisted history cannot publish
     * sequences that the durable store already rejected.
     */
    default long latestWindowSequence() {
        return 0L;
    }

    int getMaxRecords();

    String storage();

    boolean survivesRestart();

    void clear();

    record Snapshot(
            List<TrafficRecord> traffic,
            List<AnomalyRecord> anomalies,
            List<DecisionRecord> decisions,
            List<LimitRecord> limits) {
    }
}
