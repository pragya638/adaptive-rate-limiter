package com.example.ratelimiter.api;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TrafficRunPersistence {

    private final TrafficRunRepository runRepository;
    private final TrafficRunSampleRepository sampleRepository;

    public TrafficRunPersistence(TrafficRunRepository runRepository,
            TrafficRunSampleRepository sampleRepository) {
        this.runRepository = runRepository;
        this.sampleRepository = sampleRepository;
    }

    @Transactional
    public TrafficRunDto create(String id, TargetExecutionPlan plan, TrafficRunRequest request,
            TrafficSource source, int requestCount, int intervalMillis, int concurrency, int durationSeconds,
            Integer requestsPerSecond, int currentLimit, Integer baselineLimit, Instant startedAt) {
        TrafficRunEntity run = new TrafficRunEntity(id, plan.targetId(), plan.targetName(),
                request == null ? TrafficRunMode.STATIC : request.resolvedMode(),
                request == null ? TrafficPattern.NORMAL : request.resolvedPattern(),
                source,
                requestCount, intervalMillis, concurrency, durationSeconds, requestsPerSecond,
                currentLimit, baselineLimit, startedAt);
        runRepository.save(run);
        return toDto(run, List.of());
    }

    @Transactional
    public void recordSample(String runId, TrafficRunSampleDto sample, boolean successful) {
        TrafficRunEntity run = runRepository.findById(runId).orElse(null);
        if (run == null || run.getStatus() != TrafficRunStatus.RUNNING) {
            return;
        }
        sampleRepository.save(new TrafficRunSampleEntity(runId, sample));
        run.record(sample, successful);
    }

    @Transactional
    public void complete(String runId, Instant finishedAt) {
        runRepository.findById(runId).ifPresent(run -> {
            if (run.getStatus() == TrafficRunStatus.RUNNING) {
                run.complete(finishedAt);
            }
        });
    }

    @Transactional
    public void fail(String runId, Instant finishedAt, String error) {
        runRepository.findById(runId).ifPresent(run -> {
            if (run.getStatus() == TrafficRunStatus.RUNNING) {
                run.fail(finishedAt, error);
            }
        });
    }

    @Transactional
    public void cancel(String runId, Instant finishedAt, String reason) {
        runRepository.findById(runId).ifPresent(run -> {
            if (run.getStatus() == TrafficRunStatus.RUNNING) {
                run.cancel(finishedAt, reason);
            }
        });
    }

    @Transactional(readOnly = true)
    public Optional<TrafficRunDto> find(String runId) {
        return runRepository.findById(runId).map(this::toDto);
    }

    @Transactional(readOnly = true)
    public Optional<TrafficRunStatus> status(String runId) {
        return runRepository.findById(runId).map(TrafficRunEntity::getStatus);
    }

    @Transactional(readOnly = true)
    public List<TrafficRunDto> listForTarget(Long targetId, int limit) {
        return runRepository.findByTargetIdOrderByStartedAtDesc(targetId).stream()
                .limit(Math.max(0, limit))
                .map(this::toDto)
                .toList();
    }

    @Transactional
    public int failStaleRunning(Instant finishedAt, String error) {
        List<TrafficRunEntity> stale = runRepository.findByStatus(TrafficRunStatus.RUNNING);
        for (TrafficRunEntity run : stale) {
            run.fail(finishedAt, error);
        }
        return stale.size();
    }

    @Transactional
    public void trim(int maxStoredRuns) {
        if (maxStoredRuns < 1) {
            return;
        }
        int finishedKept = 0;
        for (TrafficRunEntity run : runRepository.findAllByOrderByStartedAtDesc()) {
            if (run.getStatus() == TrafficRunStatus.RUNNING) {
                continue;
            }
            finishedKept++;
            if (finishedKept > maxStoredRuns) {
                sampleRepository.deleteByRunId(run.getId());
                runRepository.delete(run);
            }
        }
    }

    private TrafficRunDto toDto(TrafficRunEntity run) {
        List<TrafficRunSampleDto> samples = sampleRepository
                .findByRunIdOrderBySampleIndexAsc(run.getId()).stream()
                .map(TrafficRunSampleEntity::toDto)
                .toList();
        return toDto(run, samples);
    }

    private TrafficRunDto toDto(TrafficRunEntity run, List<TrafficRunSampleDto> samples) {
        long averageLatency = run.getAllowedRequests() == 0
                ? 0
                : run.getTotalLatencyMs() / run.getAllowedRequests();
        return new TrafficRunDto(
                run.getId(),
                run.getTargetId(),
                run.getTargetName(),
                run.getMode(),
                run.getPattern(),
                run.getTrafficSource(),
                run.getStatus(),
                run.getStartedAt(),
                run.getFinishedAt(),
                run.getRequestCount(),
                run.getIntervalMillis(),
                run.getConcurrency(),
                run.getDurationSeconds(),
                run.getRequestsPerSecond(),
                run.getCompletedRequests(),
                run.getAllowedRequests(),
                run.getRejectedRequests(),
                run.getSuccessfulRequests(),
                run.getFailedRequests(),
                run.getUpstreamRateLimited(),
                averageLatency,
                run.getCurrentLimit(),
                run.getBaselineLimit(),
                run.getLatestEwma(),
                run.getLatestAnomalyScore(),
                run.getLatestAnomalyLabel(),
                run.getLatestDecision(),
                run.getLatestReason(),
                samples,
                run.getError());
    }
}
