package com.example.ratelimiter.api;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface TrafficRunSampleRepository extends JpaRepository<TrafficRunSampleEntity, Long> {

    List<TrafficRunSampleEntity> findByRunIdOrderBySampleIndexAsc(String runId);

    long deleteByRunId(String runId);
}
