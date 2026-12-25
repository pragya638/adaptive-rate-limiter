package com.example.ratelimiter.history;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface DashboardHistoryEntryRepository extends JpaRepository<DashboardHistoryEntryEntity, Long> {

    Optional<DashboardHistoryEntryEntity> findTopByKindOrderByWindowSequenceDesc(DashboardHistoryKind kind);

    List<DashboardHistoryEntryEntity> findByKindOrderByWindowSequenceAsc(DashboardHistoryKind kind);

    long countByKind(DashboardHistoryKind kind);
}
