package com.example.ratelimiter.gateway.adaptive;

import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ratelimiter.api.ApiTarget;
import com.example.ratelimiter.api.ApiTargetRepository;

/**
 * Durable store for gateway adaptive decisions, backed by the shared database
 * so the decision log survives backend restarts.
 */
@Component
public class GatewayDecisionLogStore {

    private static final Logger log = LoggerFactory.getLogger(GatewayDecisionLogStore.class);
    private static final int MAX_RECORDS = 500;

    private final GatewayDecisionLogRepository repository;
    private final ApiTargetRepository targetRepository;
    private final TransactionTemplate writeTransactions;
    private final TransactionTemplate readTransactions;

    public GatewayDecisionLogStore(GatewayDecisionLogRepository repository,
            ApiTargetRepository targetRepository,
            PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.targetRepository = targetRepository;
        this.writeTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions.setReadOnly(true);
    }

    public void save(GatewayDecisionLogEntry entry) {
        if (entry == null) {
            return;
        }
        try {
            writeTransactions.executeWithoutResult(status -> {
                String targetName = targetRepository.findById(entry.targetId())
                        .map(ApiTarget::getName)
                        .orElse("Target " + entry.targetId());
                repository.save(GatewayDecisionLogEntity.from(entry, targetName));
                trim();
            });
        } catch (Exception ex) {
            log.warn("Failed to persist gateway adaptive decision for target {}", entry.targetId(), ex);
        }
    }

    public String targetName(long targetId) {
        return targetRepository.findById(targetId)
                .map(ApiTarget::getName)
                .orElse("Target " + targetId);
    }

    public List<GatewayDecisionLogEntry> recent(Long targetId, int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        return Objects.requireNonNull(readTransactions.execute(status -> {
            List<GatewayDecisionLogEntity> entities = targetId == null
                    ? repository.findTop200ByOrderByIdDesc()
                    : repository.findTop200ByTargetIdOrderByIdDesc(targetId);
            return entities.stream()
                    .limit(safeLimit)
                    .map(GatewayDecisionLogEntity::toEntry)
                    .toList();
        }));
    }

    private void trim() {
        long excess = repository.count() - MAX_RECORDS;
        if (excess <= 0L) {
            return;
        }
        List<GatewayDecisionLogEntity> all = repository.findAllByOrderByIdAsc();
        int remove = (int) Math.min(excess, all.size());
        repository.deleteAllInBatch(all.subList(0, remove));
    }
}
