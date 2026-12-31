package com.example.ratelimiter.demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.example.ratelimiter.api.ApiTarget;
import com.example.ratelimiter.api.ApiTargetRepository;
import com.example.ratelimiter.config.ClientIdentityProperties;
import com.example.ratelimiter.gateway.adaptive.GatewayAdaptiveLimiter;
import com.example.ratelimiter.gateway.adaptive.GatewayAdaptiveStatusDto;

/**
 * Drives the four guided demo scenes using real HTTP requests through the
 * gateway. Client credentials stay server-side and are never exposed in the UI.
 */
@Service
public class GatewayDemoSceneService {

    private static final Logger log = LoggerFactory.getLogger(GatewayDemoSceneService.class);

    public enum Scene {
        NORMAL,
        LEGIT_BURST,
        FLOOD,
        IDLE
    }

    public record ClientCounts(long status200, long status429, long other) {
        public long total() {
            return status200 + status429 + other;
        }
    }

    public record TargetOption(long id, String name) {
    }

    public record SceneStatus(
            String scene,
            boolean running,
            long targetId,
            String targetName,
            Instant startedAt,
            Instant finishedAt,
            String expected,
            String error,
            Map<String, ClientCounts> counts,
            List<TargetOption> targets) {
    }

    private final ApiTargetRepository targetRepository;
    private final ClientIdentityProperties identityProperties;
    private final GatewayAdaptiveLimiter adaptiveLimiter;
    private final HttpClient httpClient;
    private final String gatewayBaseUrl;
    private final ExecutorService workers = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "gateway-demo-scene");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicReference<Run> active = new AtomicReference<>();

    public GatewayDemoSceneService(
            ApiTargetRepository targetRepository,
            ClientIdentityProperties identityProperties,
            GatewayAdaptiveLimiter adaptiveLimiter,
            @Value("${server.port:8080}") int serverPort) {
        this.targetRepository = targetRepository;
        this.identityProperties = identityProperties;
        this.adaptiveLimiter = adaptiveLimiter;
        this.gatewayBaseUrl = "http://127.0.0.1:" + serverPort + "/gateway/";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public synchronized SceneStatus start(Scene scene, long targetId) {
        if (scene == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown demo scene.");
        }
        Run current = active.get();
        if (current != null && current.running.get()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A demo scene is already running.");
        }
        String targetName = targetRepository.findById(targetId)
                .map(ApiTarget::getName)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Target not found."));
        Run run = new Run(scene, targetId, targetName);
        active.set(run);
        workers.submit(() -> execute(run));
        return run.status();
    }

    public synchronized SceneStatus stop() {
        Run current = active.get();
        if (current != null && current.running.get()) {
            current.cancelled.set(true);
            current.finishedAt = Instant.now();
            current.running.set(false);
        }
        return current == null ? idleStatus() : current.status();
    }

    public SceneStatus status() {
        Run current = active.get();
        return current == null ? idleStatus() : current.status();
    }

    private List<TargetOption> targetOptions() {
        return targetRepository.findAllByOrderByCreatedAtDesc().stream()
                .map(target -> new TargetOption(target.getId(), target.getName()))
                .toList();
    }

    private SceneStatus idleStatus() {
        return new SceneStatus(null, false, 0L, null, null, null, null, null, Map.of(), targetOptions());
    }

    private void execute(Run run) {
        try {
            if (run.scene == Scene.IDLE) {
                waitWhileActive(run, Duration.ofSeconds(65));
                return;
            }
            waitForWindowAlignment(run);
            switch (run.scene) {
                case NORMAL -> sendNormal(run);
                case LEGIT_BURST -> sendLegitBurst(run);
                case FLOOD -> sendFlood(run);
                case IDLE -> {
                }
            }
        } catch (Exception ex) {
            log.warn("Demo scene {} failed for target {}", run.scene, run.targetId, ex);
            run.error = "The scene could not reach the gateway. Check backend logs.";
        } finally {
            run.finishedAt = Instant.now();
            run.running.set(false);
        }
    }

    private void waitForWindowAlignment(Run run) {
        long intervalMillis = Math.max(1000L, adaptiveLimiter.status().observationIntervalSeconds() * 1000L);
        Instant lastEvaluated = adaptiveLimiter.status().targets().stream()
                .filter(target -> target.targetId() == run.targetId)
                .map(GatewayAdaptiveStatusDto.TargetStatus::lastEvaluatedAt)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        if (lastEvaluated == null) {
            sendOne(run, "mobile-app");
            lastEvaluated = adaptiveLimiter.status().targets().stream()
                    .filter(target -> target.targetId() == run.targetId)
                    .map(GatewayAdaptiveStatusDto.TargetStatus::lastEvaluatedAt)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(Instant.now());
            intervalMillis = Math.max(1000L, adaptiveLimiter.status().observationIntervalSeconds() * 1000L);
        }
        Instant nextBoundary = lastEvaluated.plusMillis(intervalMillis).plusMillis(200);
        long waitMillis = Math.max(0L, Duration.between(Instant.now(), nextBoundary).toMillis());
        if (waitMillis > 0L && waitMillis < intervalMillis - 3000L) {
            waitWhileActive(run, Duration.ofMillis(waitMillis));
        }
    }

    private void sendNormal(Run run) {
        for (int i = 0; i < 12 && run.running.get(); i++) {
            sendOne(run, "mobile-app");
            waitWhileActive(run, Duration.ofMillis(800));
        }
    }

    private void sendLegitBurst(Run run) {
        sendBatch(run, "mobile-app", 40, 20);
    }

    private void sendFlood(Run run) {
        Semaphore slots = new Semaphore(32);
        AtomicBoolean started = new AtomicBoolean();
        workers.submit(() -> {
            started.set(true);
            sendBatch(run, "mobile-app", 6, 6, slots);
        });
        while (!started.get() && run.running.get()) {
            Thread.onSpinWait();
        }
        waitWhileActive(run, Duration.ofMillis(400));
        sendBatch(run, "suspicious-client", 120, 30, slots);
    }

    private void sendBatch(Run run, String clientId, int count, int concurrency) {
        sendBatch(run, clientId, count, concurrency, new Semaphore(concurrency));
    }

    private void sendBatch(Run run, String clientId, int count, int concurrency, Semaphore slots) {
        ExecutorService batch = Executors.newFixedThreadPool(Math.max(1, concurrency));
        try {
            for (int i = 0; i < count && run.running.get(); i++) {
                slots.acquire();
                batch.submit(() -> {
                    try {
                        sendOne(run, clientId);
                    } finally {
                        slots.release();
                    }
                });
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            batch.shutdown();
        }
        try {
            while (!batch.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)) {
                if (!run.running.get()) {
                    batch.shutdownNow();
                    break;
                }
            }
        } catch (InterruptedException ex) {
            batch.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void sendOne(Run run, String clientId) {
        if (!run.running.get()) {
            return;
        }
        String apiKey = identityProperties.getApiKeys().get(clientId);
        if (apiKey == null || apiKey.isBlank()) {
            run.error = "Demo client credentials are not configured on this backend.";
            run.running.set(false);
            return;
        }
        String url = gatewayBaseUrl + run.targetId + "/";
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("Accept", "application/json")
                .header("X-Client-Id", clientId)
                .header(identityProperties.getApiKeyHeader(), apiKey)
                .GET();
        try {
            HttpResponse<Void> response = httpClient.send(
                    builder.build(), HttpResponse.BodyHandlers.discarding());
            run.record(clientId, response.statusCode());
        } catch (Exception ex) {
            run.record(clientId, 0);
        }
    }

    private void waitWhileActive(Run run, Duration duration) {
        long remainingMillis = duration.toMillis();
        while (remainingMillis > 0L && run.running.get()) {
            long sleepMillis = Math.min(200L, remainingMillis);
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            remainingMillis -= sleepMillis;
        }
    }

    private static String expectedOutcome(Scene scene) {
        return switch (scene) {
            case NORMAL -> "Limit should stay or rise; ML: normal";
            case LEGIT_BURST -> "Low-error burst: limit should stay or rise; ML: normal";
            case FLOOD -> "suspicious-client gets 429s, mobile-app stays 200; ML: anomaly, limit decreases";
            case IDLE -> "Traffic stops; limit moves back toward 60";
        };
    }

    private final class Run {
        private final Scene scene;
        private final long targetId;
        private final String targetName;
        private final Instant startedAt = Instant.now();
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final Map<String, AtomicLong[]> counters = new LinkedHashMap<>();
        private volatile Instant finishedAt;
        private volatile String error;

        private Run(Scene scene, long targetId, String targetName) {
            this.scene = scene;
            this.targetId = targetId;
            this.targetName = targetName;
        }

        private synchronized AtomicLong[] counter(String clientId) {
            return counters.computeIfAbsent(clientId,
                    key -> new AtomicLong[] { new AtomicLong(), new AtomicLong(), new AtomicLong() });
        }

        private void record(String clientId, int status) {
            AtomicLong[] values = counter(clientId);
            if (status == 200) {
                values[0].incrementAndGet();
            } else if (status == 429) {
                values[1].incrementAndGet();
            } else {
                values[2].incrementAndGet();
            }
        }

        private SceneStatus status() {
            Map<String, ClientCounts> counts = new LinkedHashMap<>();
            synchronized (this) {
                counters.forEach((clientId, values) -> counts.put(clientId,
                        new ClientCounts(values[0].get(), values[1].get(), values[2].get())));
            }
            return new SceneStatus(scene.name(), running.get(), targetId, targetName,
                    startedAt, finishedAt, expectedOutcome(scene), error, counts, targetOptions());
        }
    }
}
