package com.example.ratelimiter.history;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ratelimiter.history.DashboardHistoryDto.AnomalyRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.DecisionRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.LimitRecord;
import com.example.ratelimiter.history.DashboardHistoryDto.TrafficRecord;

/**
 * Durable, bounded dashboard history backed by the shared relational store.
 *
 * <p>Retention is applied independently per series. Each write runs in a
 * transaction that commits before the monitor lock is released, so duplicate or
 * older sequences are discarded reliably before they reach the unique
 * {@code (kind, window_sequence)} constraint.
 */
@Component
public class JpaDashboardHistoryStore implements DashboardHistoryStore {

    private final DashboardHistoryEntryRepository repository;
    private final int maxRecords;
    private final TransactionTemplate writeTransactions;
    private final TransactionTemplate readTransactions;

    public JpaDashboardHistoryStore(DashboardHistoryEntryRepository repository,
            DashboardHistoryProperties properties,
            PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.maxRecords = properties.getMaxRecords();
        this.writeTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions.setReadOnly(true);
    }

    @Override
    public synchronized void recordTraffic(TrafficRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("traffic record cannot be null");
        }
        DashboardHistoryEntryEntity entry = DashboardHistoryEntryEntity.traffic(record);
        writeTransactions.executeWithoutResult(status -> append(entry));
    }

    @Override
    public synchronized void recordEvaluation(AnomalyRecord anomaly, DecisionRecord decision, LimitRecord limit) {
        if (anomaly == null || decision == null || limit == null) {
            throw new IllegalArgumentException("evaluation history records cannot be null");
        }
        DashboardHistoryEntryEntity anomalyEntry = DashboardHistoryEntryEntity.anomaly(anomaly);
        DashboardHistoryEntryEntity decisionEntry = DashboardHistoryEntryEntity.decision(decision);
        DashboardHistoryEntryEntity limitEntry = DashboardHistoryEntryEntity.limit(limit);
        writeTransactions.executeWithoutResult(status -> {
            append(anomalyEntry);
            append(decisionEntry);
            append(limitEntry);
        });
    }

    @Override
    public synchronized void recordAnomaly(AnomalyRecord anomaly) {
        if (anomaly == null) {
            throw new IllegalArgumentException("anomaly record cannot be null");
        }
        DashboardHistoryEntryEntity anomalyEntry = DashboardHistoryEntryEntity.anomaly(anomaly);
        writeTransactions.executeWithoutResult(status -> append(anomalyEntry));
    }

    @Override
    public synchronized Snapshot snapshot() {
        return Objects.requireNonNull(readTransactions.execute(status -> new Snapshot(
                repository.findByKindOrderByWindowSequenceAsc(DashboardHistoryKind.TRAFFIC).stream()
                        .map(DashboardHistoryEntryEntity::toTraffic)
                        .toList(),
                repository.findByKindOrderByWindowSequenceAsc(DashboardHistoryKind.ANOMALY).stream()
                        .map(DashboardHistoryEntryEntity::toAnomaly)
                        .toList(),
                repository.findByKindOrderByWindowSequenceAsc(DashboardHistoryKind.DECISION).stream()
                        .map(DashboardHistoryEntryEntity::toDecision)
                        .toList(),
                repository.findByKindOrderByWindowSequenceAsc(DashboardHistoryKind.LIMIT).stream()
                        .map(DashboardHistoryEntryEntity::toLimit)
                        .toList())));
    }

    @Override
    public synchronized long latestWindowSequence() {
        return Objects.requireNonNull(readTransactions.execute(status -> {
            long latest = 0L;
            for (DashboardHistoryKind kind : DashboardHistoryKind.values()) {
                latest = Math.max(latest, repository
                        .findTopByKindOrderByWindowSequenceDesc(kind)
                        .map(DashboardHistoryEntryEntity::getWindowSequence)
                        .orElse(0L));
            }
            return latest;
        }));
    }

    @Override
    public int getMaxRecords() {
        return maxRecords;
    }

    @Override
    public String storage() {
        return "DATABASE";
    }

    @Override
    public boolean survivesRestart() {
        return true;
    }

    @Override
    public synchronized void clear() {
        writeTransactions.executeWithoutResult(status -> repository.deleteAllInBatch());
    }

    private void append(DashboardHistoryEntryEntity entry) {
        Optional<DashboardHistoryEntryEntity> latest = repository
                .findTopByKindOrderByWindowSequenceDesc(entry.getKind());
        if (latest.isPresent() && latest.get().getWindowSequence() >= entry.getWindowSequence()) {
            return;
        }
        repository.save(entry);
        trim(entry.getKind());
    }

    private void trim(DashboardHistoryKind kind) {
        long excess = repository.countByKind(kind) - maxRecords;
        if (excess <= 0) {
            return;
        }
        List<DashboardHistoryEntryEntity> oldest = repository
                .findByKindOrderByWindowSequenceAsc(kind);
        repository.deleteAllInBatch(new ArrayList<>(oldest.subList(0, (int) excess)));
    }
}
