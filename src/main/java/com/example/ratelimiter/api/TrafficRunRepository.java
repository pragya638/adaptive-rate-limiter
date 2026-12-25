package com.example.ratelimiter.api;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface TrafficRunRepository extends JpaRepository<TrafficRunEntity, String> {

    List<TrafficRunEntity> findByTargetIdOrderByStartedAtDesc(Long targetId);

    List<TrafficRunEntity> findAllByOrderByStartedAtDesc();

    List<TrafficRunEntity> findByStatus(TrafficRunStatus status);

    long deleteByTargetId(Long targetId);
}
