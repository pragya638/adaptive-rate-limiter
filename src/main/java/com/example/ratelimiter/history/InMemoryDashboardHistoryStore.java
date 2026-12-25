package com.example.ratelimiter.history;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.ToLongFunction;

import com.example.ratelimiter.history.DashboardHistoryDto.AnomalyRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.DecisionRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.LimitRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.TrafficRecord;

/**
 * Thread-safe, bounded, in-memory history used by focused unit tests and as the
 * non-durable fallback when no persistence context is available.
 */
public class InMemoryDashboardHistoryStore implements DashboardHistoryStore {

    private final int maxRecords;
    private final Deque<TrafficRecord> traffic = new ArrayDeque<>();
    private final Deque<AnomalyRecord> anomalies = new ArrayDeque<>();
    private final Deque<DecisionRecord> decisions = new ArrayDeque<>();
    private final Deque<LimitRecord> limits = new ArrayDeque<>();

    public InMemoryDashboardHistoryStore(DashboardHistoryProperties properties) {
        this(properties.getMaxRecords());
    }

    public InMemoryDashboardHistoryStore(int maxRecords) {
        if (maxRecords < 1) {
            throw new IllegalArgumentException("maxRecords must be at least 1");
        }
        this.maxRecords = maxRecords;
    }

    @Override
    public synchronized void recordTraffic(TrafficRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("traffic record cannot be null");
        }
        append(traffic, record, TrafficRecord::windowSequence);
    }

    @Override
    public synchronized void recordEvaluation(AnomalyRecord anomaly, DecisionRecord decision, LimitRecord limit) {
        if (anomaly == null || decision == null || limit == null) {
            throw new IllegalArgumentException("evaluation history records cannot be null");
        }
        append(anomalies, anomaly, AnomalyRecord::windowSequence);
        append(decisions, decision, DecisionRecord::windowSequence);
        append(limits, limit, LimitRecord::windowSequence);
    }

    @Override
    public synchronized void recordAnomaly(AnomalyRecord anomaly) {
        if (anomaly == null) {
            throw new IllegalArgumentException("anomaly record cannot be null");
        }
        append(anomalies, anomaly, AnomalyRecord::windowSequence);
    }

    @Override
    public synchronized Snapshot snapshot() {
        return new Snapshot(
                List.copyOf(traffic),
                List.copyOf(anomalies),
                List.copyOf(decisions),
                List.copyOf(limits));
    }

    @Override
    public synchronized long latestWindowSequence() {
        return Math.max(
                Math.max(lastSequence(traffic, TrafficRecord::windowSequence),
                        lastSequence(anomalies, AnomalyRecord::windowSequence)),
                Math.max(lastSequence(decisions, DecisionRecord::windowSequence),
                        lastSequence(limits, LimitRecord::windowSequence)));
    }

    @Override
    public int getMaxRecords() {
        return maxRecords;
    }

    @Override
    public String storage() {
        return "MEMORY";
    }

    @Override
    public boolean survivesRestart() {
        return false;
    }

    @Override
    public synchronized void clear() {
        traffic.clear();
        anomalies.clear();
        decisions.clear();
        limits.clear();
    }

    private static <T> long lastSequence(Deque<T> records, ToLongFunction<T> sequence) {
        T last = records.peekLast();
        return last == null ? 0L : sequence.applyAsLong(last);
    }

    private <T> void append(Deque<T> records, T record, ToLongFunction<T> sequence) {
        long nextSequence = sequence.applyAsLong(record);
        if (!records.isEmpty() && sequence.applyAsLong(records.peekLast()) >= nextSequence) {
            return;
        }
        records.addLast(record);
        while (records.size() > maxRecords) {
            records.removeFirst();
        }
    }
}
