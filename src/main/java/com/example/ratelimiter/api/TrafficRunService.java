package com.example.ratelimiter.api;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import jakarta.annotation.PreDestroy;
import org.springframework.web.server.ResponseStatusException;

import com.example.ratelimiter.adaptive.AdaptiveDecision;
import com.example.ratelimiter.adaptive.AdaptiveDecisionEngine;
import com.example.ratelimiter.adaptive.AdaptiveEngineProperties;
import com.example.ratelimiter.adaptive.AnomalyAssessment;
import com.example.ratelimiter.adaptive.AnomalyAssessmentProvider;
import com.example.ratelimiter.adaptive.TrafficAssessment;

@Service
public class TrafficRunService {

    private final ApiTargetService targetService;
    private final GatewayReplayClient replayClient;
    private final TrafficRunPersistence persistence;
    private final AnomalyAssessmentProvider anomalyAssessmentProvider;
    private final Clock clock;
    private final int maxRequests;
    private final int minIntervalMillis;
    private final int maxIntervalMillis;
    private final int maxActiveRuns;
    private final int maxStoredRuns;
    private final int maxConcurrency;
    private final int maxDurationSeconds;
    private final DatasetParserValidator datasetParserValidator;

    private final AtomicInteger activeRuns = new AtomicInteger();
    private final Map<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "traffic-run");
        t.setDaemon(true);
        return t;
    });

    public TrafficRunService(
            ApiTargetService targetService,
            GatewayReplayClient replayClient,
            TrafficRunPersistence persistence,
            AnomalyAssessmentProvider anomalyAssessmentProvider,
            Clock clock,
            DatasetParserValidator datasetParserValidator,
            @Value("${app.runner.max-requests:200}") int maxRequests,
            @Value("${app.runner.min-interval-ms:100}") int minIntervalMillis,
            @Value("${app.runner.max-interval-ms:60000}") int maxIntervalMillis,
            @Value("${app.runner.max-active-runs:2}") int maxActiveRuns,
            @Value("${app.runner.max-stored-runs:100}") int maxStoredRuns) {
        this.targetService = targetService;
        this.replayClient = replayClient;
        this.persistence = persistence;
        this.anomalyAssessmentProvider = anomalyAssessmentProvider;
        this.clock = clock;
        this.datasetParserValidator = datasetParserValidator;
        this.maxRequests = Math.max(1, maxRequests);
        this.minIntervalMillis = Math.max(1, minIntervalMillis);
        this.maxIntervalMillis = Math.max(this.minIntervalMillis, maxIntervalMillis);
        this.maxActiveRuns = Math.max(1, maxActiveRuns);
        this.maxStoredRuns = Math.max(1, maxStoredRuns);
        this.maxConcurrency = 10;
        this.maxDurationSeconds = 300;
    }

    public DatasetValidationResponse validateDataset(Long targetId, org.springframework.web.multipart.MultipartFile file) {
        targetService.executionPlan(targetId); // ensure registered target exists
        DatasetValidationResult result = datasetParserValidator.parseAndValidate(file);
        return new DatasetValidationResponse(result.valid(), result.fileName(), result.fileType(), result.recordCount(), result.errors());
    }

    public TrafficRunDto startDataset(Long targetId, org.springframework.web.multipart.MultipartFile file, DatasetReplayStartRequest request) {
        if (shuttingDown.get()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner is shutting down.");
        }
        TargetExecutionPlan plan = targetService.executionPlan(targetId); // rejects unregistered target
        DatasetValidationResult validation = datasetParserValidator.parseAndValidate(file);
        if (!validation.valid()) {
            throw new DatasetValidationException(validation);
        }
        List<DatasetRecord> records = validation.records();
        if (records.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Dataset must contain at least one valid record.");
        }
        if (records.size() > maxRequests) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Dataset record count exceeds maximum of " + maxRequests + ".");
        }
        DatasetReplayStartRequest req = request == null ? new DatasetReplayStartRequest(1, maxDurationSeconds) : request;
        int concurrency = Math.min(maxConcurrency, req.resolvedConcurrency());
        int durationSeconds = Math.min(maxDurationSeconds, req.resolvedMaxDurationSeconds());
        if (activeRuns.incrementAndGet() > maxActiveRuns) {
            activeRuns.decrementAndGet();
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many traffic runs are active. Wait for one to finish and retry.");
        }
        if (shuttingDown.get()) {
            activeRuns.decrementAndGet();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner is shutting down.");
        }
        String runId = UUID.randomUUID().toString();
        AtomicBoolean cancel = new AtomicBoolean(false);
        cancelFlags.put(runId, cancel);
        int baseline = plan.limit().maxRequests();
        try {
            persistence.create(runId, plan, new TrafficRunRequest(TrafficRunMode.STATIC, TrafficPattern.NORMAL, records.size(), concurrency, 0, durationSeconds, null, null),
                    TrafficSource.DATASET_REPLAY, records.size(), 0, concurrency, durationSeconds, null, baseline, baseline, clock.instant());
            final int fConcurrency = concurrency;
            final int fDuration = durationSeconds;
            executor.execute(() -> executeDataset(runId, plan, records, fConcurrency, fDuration, cancel));
        } catch (ResponseStatusException ex) {
            activeRuns.decrementAndGet(); cancelFlags.remove(runId);
            try { persistence.fail(runId, clock.instant(), "Traffic run could not be started."); } catch (RuntimeException ignored) { }
            throw ex;
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            activeRuns.decrementAndGet(); cancelFlags.remove(runId);
            try { persistence.fail(runId, clock.instant(), "Traffic runner is shutting down."); } catch (RuntimeException ignored) { }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner is shutting down.", ex);
        } catch (RuntimeException ex) {
            activeRuns.decrementAndGet(); cancelFlags.remove(runId);
            try { persistence.fail(runId, clock.instant(), "Traffic run could not be started."); } catch (RuntimeException ignored) { }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner could not start. Retry shortly.", ex);
        }
        try { persistence.trim(maxStoredRuns); } catch (RuntimeException ignored) { }
        return persistence.find(runId).orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Traffic run could not be stored."));
    }

    public TrafficRunDto start(Long targetId, TrafficRunRequest request) {
        if (shuttingDown.get()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner is shutting down.");
        }
        TargetExecutionPlan plan = targetService.executionPlan(targetId);
        TrafficRunRequest req = request == null ? new TrafficRunRequest(TrafficRunMode.STATIC, TrafficPattern.NORMAL, 10, 1, 500, null, null, null) : request;
        if (req.requestCount() != null && (req.requestCount() < 1 || req.requestCount() > maxRequests)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "requestCount must be between 1 and " + maxRequests + ".");
        }
        if (req.intervalMillis() != null && (req.intervalMillis() < minIntervalMillis || req.intervalMillis() > maxIntervalMillis)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "intervalMillis must be between " + minIntervalMillis + " and " + maxIntervalMillis + ".");
        }
        int requestCount = req.resolvedRequestCount(Math.min(10, maxRequests), maxRequests);
        int intervalMillis = req.resolvedIntervalMillis(500, minIntervalMillis, maxIntervalMillis);
        int durationSeconds = Math.min(maxDurationSeconds, req.resolvedDurationSeconds());
        Integer rps = req.resolvedRequestsPerSecond();
        if (rps != null) {
            intervalMillis = Math.max(minIntervalMillis, Math.min(maxIntervalMillis, 1000 / rps));
        }
        int concurrency = Math.min(maxConcurrency, req.resolvedConcurrency());
        if (concurrency < 1) concurrency = 1;
        if (durationSeconds < 0 || durationSeconds > maxDurationSeconds) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "durationSeconds must be between 0 and " + maxDurationSeconds + ".");
        }
        if (activeRuns.incrementAndGet() > maxActiveRuns) {
            activeRuns.decrementAndGet();
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many traffic runs are active. Wait for one to finish and retry.");
        }
        if (shuttingDown.get()) {
            activeRuns.decrementAndGet();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner is shutting down.");
        }

        String runId = UUID.randomUUID().toString();
        AtomicBoolean cancel = new AtomicBoolean(false);
        cancelFlags.put(runId, cancel);
        int baseline = plan.limit().maxRequests();
        try {
            if (shuttingDown.get()) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner is shutting down.");
            }
            persistence.create(runId, plan, req, TrafficSource.PROFILE_SIMULATION, requestCount, intervalMillis, concurrency, durationSeconds, rps, baseline, req.resolvedMode() == TrafficRunMode.ADAPTIVE ? baseline : null, clock.instant());
            final int fInterval = intervalMillis;
            final int fConcurrency = concurrency;
            final int fDuration = durationSeconds;
            final Long fSeed = req.resolvedSeed();
            executor.execute(() -> execute(runId, plan, req.resolvedMode(), req.resolvedPattern(), requestCount, fInterval, fConcurrency, fDuration, fSeed, cancel));
        } catch (ResponseStatusException ex) {
            activeRuns.decrementAndGet();
            cancelFlags.remove(runId);
            try { persistence.fail(runId, clock.instant(), "Traffic run could not be started."); } catch (RuntimeException ignored) { }
            throw ex;
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            activeRuns.decrementAndGet();
            cancelFlags.remove(runId);
            try { persistence.fail(runId, clock.instant(), "Traffic runner is shutting down."); } catch (RuntimeException ignored) { }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner is shutting down.", ex);
        } catch (RuntimeException ex) {
            activeRuns.decrementAndGet();
            cancelFlags.remove(runId);
            try { persistence.fail(runId, clock.instant(), "Traffic run could not be started."); } catch (RuntimeException ignored) { }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic runner could not start. Retry shortly.", ex);
        }
        try { persistence.trim(maxStoredRuns); } catch (RuntimeException ignored) { }
        return persistence.find(runId).orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Traffic run could not be stored."));
    }
    public TrafficRunDto get(String runId) {
        return persistence.find(runId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Traffic run " + runId + " was not found."));
    }

    public List<TrafficRunDto> listForTarget(Long targetId) {
        return persistence.listForTarget(targetId, maxStoredRuns);
    }

    public TrafficRunDto cancel(String runId) {
        AtomicBoolean flag = cancelFlags.computeIfAbsent(runId, k -> new AtomicBoolean(false));
        flag.set(true);
        TrafficRunDto run = get(runId);
        if (run.status() == TrafficRunStatus.RUNNING) {
            persistence.cancel(runId, clock.instant(), "Cancelled by user.");
        } else {
            // idempotent: completed/failed/cancelled runs keep their terminal state
        }
        return get(runId);
    }

    private void executeDataset(String runId, TargetExecutionPlan plan, List<DatasetRecord> records,
            int concurrency, int durationSeconds, AtomicBoolean cancel) {
        AtomicInteger index = new AtomicInteger(0);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>(null);
        long startMs = clock.millis();
        long deadlineMs = durationSeconds > 0 ? startMs + (durationSeconds * 1000L) : Long.MAX_VALUE;
        final int baseline = plan.limit().maxRequests();

        Runnable worker = () -> {
            try {
                while (!cancel.get() && !Thread.currentThread().isInterrupted()) {
                    if (clock.millis() > deadlineMs) return;
                    int i = index.getAndIncrement();
                    if (i >= records.size()) return;
                    DatasetRecord record = records.get(i);
                    long scheduledAtMs = startMs + (record.offsetMs() == null ? 0L : record.offsetMs());
                    while (!cancel.get() && !Thread.currentThread().isInterrupted()) {
                        long now = clock.millis();
                        if (now >= scheduledAtMs) break;
                        long sleep = Math.min(200L, scheduledAtMs - now);
                        try { Thread.sleep(sleep); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                    }
                    if (cancel.get() || Thread.currentThread().isInterrupted()) return;
                    if (clock.millis() > deadlineMs) return;
                    Instant attemptedAt = clock.instant();
                    TargetMethod method = TargetMethod.parse(record.method());
                    GatewayReplayClient.ReplayGatewayResult result = replayClient.sendDataset(plan.targetId(), method, record.path(), record.queryParams(), record.headers(), record.body());
                    boolean gatewayAllowed = result.allowedByGateway();
                    boolean success = result.outcome() == TrafficRunOutcome.UPSTREAM_SUCCESS;
                    persistence.recordSample(runId, new TrafficRunSampleDto(record.recordNumber(), attemptedAt, TrafficSource.DATASET_REPLAY, result.outcome(), gatewayAllowed, result.status(), result.latencyMs(),
                            result.upstreamRateLimited(), 0, baseline, null, null, null, null, null, result.error()), success);
                }
            } catch (RuntimeException ex) {
                workerFailure.compareAndSet(null, ex);
            }
        };

        try {
            Future<?>[] futures = new Future<?>[concurrency];
            for (int c = 0; c < concurrency; c++) futures[c] = executor.submit(worker);
            for (Future<?> f : futures) {
                try { f.get(maxDurationSeconds + 30L, TimeUnit.SECONDS); } catch (Exception ex) {
                    if (workerFailure.get() == null) workerFailure.compareAndSet(null, ex);
                    f.cancel(true);
                }
            }
            TrafficRunStatus finalStatus = persistence.status(runId).orElse(TrafficRunStatus.RUNNING);
            if (finalStatus == TrafficRunStatus.RUNNING) {
                if (cancel.get()) {
                    persistence.cancel(runId, clock.instant(), "Cancelled by user.");
                } else if (workerFailure.get() != null) {
                    Throwable failure = workerFailure.get();
                    persistence.fail(runId, clock.instant(), "Traffic run failed: " + (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage()));
                } else {
                    persistence.complete(runId, clock.instant());
                }
            }
        } catch (RuntimeException ex) {
            if (persistence.status(runId).orElse(TrafficRunStatus.RUNNING) == TrafficRunStatus.RUNNING) {
                if (cancel.get()) {
                    persistence.cancel(runId, clock.instant(), "Cancelled by user.");
                } else {
                    persistence.fail(runId, clock.instant(), "Traffic run failed: " + ex.getMessage());
                }
            }
        } finally {
            cancelFlags.remove(runId);
            activeRuns.decrementAndGet();
            try { persistence.trim(maxStoredRuns); } catch (RuntimeException ignored) { }
        }
    }

    private void execute(String runId, TargetExecutionPlan plan, TrafficRunMode mode, TrafficPattern pattern,
            int requestCount, int intervalMillis, int concurrency, int durationSeconds, Long seed, AtomicBoolean cancel) {
        AtomicInteger index = new AtomicInteger(0);
        AtomicInteger completed = new AtomicInteger(0);
        AtomicInteger windowAllowed = new AtomicInteger(0);
        AtomicInteger windowRejected = new AtomicInteger(0);
        AtomicInteger windowErrors = new AtomicInteger(0);
        AtomicLong windowLatency = new AtomicLong(0);
        AtomicReference<Double> ewma = new AtomicReference<>(0.0);
        AtomicInteger currentLimit = new AtomicInteger(plan.limit().maxRequests());
        AtomicReference<AnomalyAssessment> lastAnomaly = new AtomicReference<>(AnomalyAssessment.unavailable());
        AtomicReference<AdaptiveDecision> lastDecision = new AtomicReference<>(null);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>(null);
        final Object evalLock = new Object();
        final int baseline = plan.limit().maxRequests();

        AdaptiveEngineProperties props = new AdaptiveEngineProperties();
        props.setMinLimit(Math.max(1, baseline / 5));
        props.setMaxLimit(Math.max(baseline, baseline * 5));
        props.setInitialLimit(baseline);
        props.setAnomalyConfirmationWindows(1);
        props.setGrowthConfirmationWindows(1);
        props.setRecoveryWindows(2);
        props.validate();
        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(props, clock);

        long startMs = clock.millis();
        long deadlineMs = durationSeconds > 0 ? startMs + (durationSeconds * 1000L) : Long.MAX_VALUE;
        int evalEvery = Math.max(1, Math.min(10, requestCount / 4 == 0 ? 1 : requestCount / 4));
        TrafficProfileScheduler scheduler = new TrafficProfileScheduler(pattern, requestCount, intervalMillis, minIntervalMillis, maxIntervalMillis, seed);

        Runnable worker = () -> {
            try {
                while (!cancel.get() && !Thread.currentThread().isInterrupted()) {
                    if (clock.millis() > deadlineMs) return;
                    int i = index.incrementAndGet();
                    if (i > requestCount) return;
                    try {
                        int delay = scheduler.delayFor(i);
                        if (i > 1 && delay > 0) Thread.sleep(delay);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (cancel.get()) return;
                    Instant attemptedAt = clock.instant();

                    Double anomalyScore = null; String anomalyLabel = null; String decisionAction = null; String decisionReason = null;
                    AnomalyAssessment a = lastAnomaly.get(); AdaptiveDecision d = lastDecision.get();
                    if (a != null && a.isAvailable()) { anomalyScore = a.getAnomalyScore(); anomalyLabel = a.getPrediction(); }
                    if (d != null) { decisionAction = d.getAction() == null ? null : d.getAction().name(); decisionReason = d.getReasonCode(); }

                    // REAL request goes through the gateway (auth + rate limit + metrics + upstream forwarding happen there).
                    GatewayReplayClient.ReplayGatewayResult result = replayClient.send(plan.targetId(), plan.method(), plan.body());
                    boolean gatewayAllowed = result.allowedByGateway();
                    boolean success = result.outcome() == TrafficRunOutcome.UPSTREAM_SUCCESS;
                    if (!gatewayAllowed) {
                        windowRejected.incrementAndGet();
                        persistence.recordSample(runId, new TrafficRunSampleDto(i, attemptedAt, result.source(), result.outcome(), false, result.status(), 0, false,
                                0, currentLimit.get(), ewma.get(), anomalyScore, anomalyLabel, decisionAction, decisionReason, result.error()), false);
                    } else {
                        windowAllowed.incrementAndGet();
                        windowLatency.addAndGet(result.latencyMs());
                        if (result.outcome() == TrafficRunOutcome.UPSTREAM_SERVER_ERROR || result.outcome() == TrafficRunOutcome.UPSTREAM_TIMEOUT || result.outcome() == TrafficRunOutcome.CONNECTION_FAILURE) {
                            windowErrors.incrementAndGet();
                        }
                        persistence.recordSample(runId, new TrafficRunSampleDto(i, attemptedAt, result.source(), result.outcome(), true, result.status(), result.latencyMs(),
                                result.upstreamRateLimited(), 0, currentLimit.get(), ewma.get(), anomalyScore, anomalyLabel, decisionAction, decisionReason, result.error()), success);
                    }

                    int done = completed.incrementAndGet();
                    if (mode == TrafficRunMode.ADAPTIVE && (done % evalEvery == 0 || i == requestCount)) {
                        synchronized (evalLock) {
                            runAdaptiveEvaluation(engine, baseline, windowAllowed, windowRejected, windowErrors, windowLatency, ewma, currentLimit, lastAnomaly, lastDecision, done, evalEvery);
                        }
                    }
                }
            } catch (RuntimeException ex) {
                workerFailure.compareAndSet(null, ex);
            }
        };

        try {
            Future<?>[] futures = new Future<?>[concurrency];
            for (int c = 0; c < concurrency; c++) futures[c] = executor.submit(worker);
            for (Future<?> f : futures) {
                try { f.get(maxDurationSeconds + 30L, TimeUnit.SECONDS); } catch (Exception ex) {
                    if (workerFailure.get() == null) workerFailure.compareAndSet(null, ex);
                    f.cancel(true);
                }
            }
            TrafficRunStatus finalStatus = persistence.status(runId).orElse(TrafficRunStatus.RUNNING);
            if (finalStatus == TrafficRunStatus.RUNNING) {
                if (cancel.get()) {
                    persistence.cancel(runId, clock.instant(), "Cancelled by user.");
                } else if (workerFailure.get() != null) {
                    Throwable failure = workerFailure.get();
                    persistence.fail(runId, clock.instant(), "Traffic run failed: " + (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage()));
                } else {
                    persistence.complete(runId, clock.instant());
                }
            }
        } catch (RuntimeException ex) {
            if (persistence.status(runId).orElse(TrafficRunStatus.RUNNING) == TrafficRunStatus.RUNNING) {
                if (cancel.get()) {
                    persistence.cancel(runId, clock.instant(), "Cancelled by user.");
                } else {
                    persistence.fail(runId, clock.instant(), "Traffic run failed: " + ex.getMessage());
                }
            }
        } finally {
            cancelFlags.remove(runId);
            activeRuns.decrementAndGet();
            try { persistence.trim(maxStoredRuns); } catch (RuntimeException ignored) { }
        }
    }

    private void runAdaptiveEvaluation(AdaptiveDecisionEngine engine, int baseline,
            AtomicInteger windowAllowed, AtomicInteger windowRejected, AtomicInteger windowErrors, AtomicLong windowLatency,
            AtomicReference<Double> ewma, AtomicInteger currentLimit,
            AtomicReference<AnomalyAssessment> lastAnomaly, AtomicReference<AdaptiveDecision> lastDecision,
            int done, int evalEvery) {
        int allowed = windowAllowed.getAndSet(0);
        int rejected = windowRejected.getAndSet(0);
        int errors = windowErrors.getAndSet(0);
        long lat = windowLatency.getAndSet(0);
        int total = allowed + rejected;
        if (total <= 0) return;
        double rate = (double) total;
        double prev = ewma.get();
        double alpha = 0.3;
        double nextEwma = prev <= 0.0 ? rate : (alpha * rate) + ((1 - alpha) * prev);
        ewma.set(nextEwma);
        double errorRate = total == 0 ? 0.0 : (double) errors / (double) total;
        double rejectionRate = total == 0 ? 0.0 : (double) rejected / (double) total;
        TrafficAssessment assessment = new TrafficAssessment(rate, nextEwma, errorRate, (long) done, (long) allowed, (long) rejected,
                (long) total, errorRate, (long) (done / Math.max(1, evalEvery)), 1.0, rejectionRate);
        AnomalyAssessment anomaly;
        try {
            anomaly = anomalyAssessmentProvider.assess(assessment);
        } catch (RuntimeException ex) {
            anomaly = AnomalyAssessment.unavailable();
        }
        if (!anomaly.isAvailable()) {
            boolean highError = errorRate >= 0.2;
            boolean spike = prev > 0 && rate / prev >= 1.5;
            boolean burst = rejected > allowed;
            if (highError || spike || burst) {
                anomaly = new AnomalyAssessment(true, Math.min(1.0, 0.5 + errorRate), "anomaly", "heuristic-fallback");
            } else {
                anomaly = new AnomalyAssessment(false, 0.1, "normal", "heuristic-fallback");
            }
        }
        lastAnomaly.set(anomaly);
        AdaptiveDecision decision = engine.evaluate(assessment, anomaly);
        lastDecision.set(decision);
        if (decision.getProposedLimit() > 0) {
            currentLimit.set(decision.getProposedLimit());
        }
        if (currentLimit.get() < 1) currentLimit.set(1);
    }

    @PreDestroy
    void shutdown() {
        shuttingDown.set(true);
        for (AtomicBoolean flag : cancelFlags.values()) { flag.set(true); }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                executor.awaitTermination(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ex) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        cancelFlags.clear();
    }
}
