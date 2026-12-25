package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class TrafficRunControllerIntegrationTest {

    private static HttpServer server;
    private static String baseUrl;
    private static final AtomicInteger HITS = new AtomicInteger();
    private static final AtomicInteger BLOCKED_HITS = new AtomicInteger();
    private static volatile CountDownLatch blockEntered;
    private static volatile CountDownLatch releaseBlock;

    @DynamicPropertySource
    static void replayProps(DynamicPropertyRegistry registry) {
        registry.add("gateway.replay.api-key", () -> "test-replay-key");
        registry.add("rate-limit.client-identity.api-keys.traffic-replay", () -> "test-replay-key");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ApiTargetRepository repository;
    @Autowired private TrafficRunRepository runRepository;
    @Autowired private TrafficRunSampleRepository sampleRepository;
    @Autowired private TrafficRunPersistence trafficRunPersistence;
    @Autowired private TrafficRunService trafficRunService;

    @BeforeAll
    static void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> { HITS.incrementAndGet(); writeJson(exchange, 200, "{\"ok\":true}"); });
        server.createContext("/block", exchange -> {
            BLOCKED_HITS.incrementAndGet();
            CountDownLatch entered = blockEntered;
            CountDownLatch release = releaseBlock;
            if (entered != null) entered.countDown();
            if (release != null) {
                try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            }
            writeJson(exchange, 200, "{\"ok\":true}");
        });
        server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopStubServer() { if (server != null) server.stop(0); }

    @BeforeEach
    void cleanState() {
        sampleRepository.deleteAll();
        runRepository.deleteAll();
        repository.deleteAll();
        HITS.set(0);
        BLOCKED_HITS.set(0);
        blockEntered = null;
        releaseBlock = null;
    }

    @Test
    void runAppliesStaticLimitAndReportsEveryAttempt() throws Exception {
        ApiTargetDto target = createTarget(2, 60);
        String started = mockMvc.perform(post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":4,\"intervalMillis\":100}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();
        TrafficRunDto run = awaitCompletion(runId);

        assertThat(run.status()).isEqualTo(TrafficRunStatus.COMPLETED);
        assertThat(run.completedRequests()).isEqualTo(4);
        assertThat(run.allowedRequests()).isEqualTo(2);
        assertThat(run.rejectedRequests()).isEqualTo(2);
        assertThat(run.samples()).hasSize(4);
        assertThat(run.samples().get(0).allowed()).isTrue();
        assertThat(run.samples().get(3).allowed()).isFalse();
        assertThat(HITS.get()).isEqualTo(2); // rejected requests never reached upstream
    }

    @Test
    void rejectsInvalidRunRequestsAndUnknownRuns() throws Exception {
        ApiTargetDto target = createTarget(5, 10);
        mockMvc.perform(post("/api/apis/{id}/runs", target.id()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":0,\"intervalMillis\":100}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/apis/{id}/runs", target.id()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":2,\"intervalMillis\":10}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/apis/runs/{runId}", "missing")).andExpect(status().isNotFound());
    }

    @Test
    void stopIsIdempotentAndTerminalStateIsStable() throws Exception {
        ApiTargetDto target = createTarget(10, 60);
        String started = mockMvc.perform(post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":20,\"intervalMillis\":500}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();

        mockMvc.perform(post("/api/apis/runs/{runId}/stop", runId)).andExpect(status().isOk());
        TrafficRunDto afterStop = awaitTerminal(runId);
        assertThat(afterStop.status()).isIn(TrafficRunStatus.CANCELLED, TrafficRunStatus.COMPLETED);

        // repeated stop is idempotent and must not flip a terminal run back to RUNNING
        mockMvc.perform(post("/api/apis/runs/{runId}/stop", runId)).andExpect(status().isOk());
        TrafficRunDto afterSecondStop = objectMapper.readValue(mockMvc.perform(get("/api/apis/runs/{runId}", runId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), TrafficRunDto.class);
        assertThat(afterSecondStop.status()).isIn(TrafficRunStatus.CANCELLED, TrafficRunStatus.COMPLETED);
        assertThat(afterSecondStop.completedRequests()).isLessThanOrEqualTo(afterSecondStop.requestCount());
    }

    @Test
    void stopOnCompletedRunDoesNotChangeTerminalState() throws Exception {
        ApiTargetDto target = createTarget(10, 60);
        String started = mockMvc.perform(post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":1,\"intervalMillis\":100}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();
        TrafficRunDto completed = awaitTerminal(runId);
        assertThat(completed.status()).isEqualTo(TrafficRunStatus.COMPLETED);

        mockMvc.perform(post("/api/apis/runs/{runId}/stop", runId)).andExpect(status().isOk());
        TrafficRunDto afterStop = objectMapper.readValue(mockMvc.perform(get("/api/apis/runs/{runId}", runId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), TrafficRunDto.class);
        assertThat(afterStop.status()).isEqualTo(TrafficRunStatus.COMPLETED);
        assertThat(afterStop.completedRequests()).isEqualTo(1);
        assertThat(afterStop.finishedAt()).isEqualTo(completed.finishedAt());
    }

    @Test
    void cancellationPreventsNewRequestsAfterStopIsObserved() throws Exception {
        // prove no new request is scheduled after cancellation is observed (interval gives a window)
        ApiTargetDto target = createTarget(100, 60);
        String started = mockMvc.perform(post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":50,\"intervalMillis\":200,\"concurrency\":1}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();
        awaitCompletedAtLeast(runId, 1);
        mockMvc.perform(post("/api/apis/runs/{runId}/stop", runId)).andExpect(status().isOk());
        TrafficRunDto cancelled = awaitTerminal(runId);
        int completedAtCancel = cancelled.completedRequests();
        assertThat(cancelled.status()).isEqualTo(TrafficRunStatus.CANCELLED);
        Thread.sleep(700); // would have scheduled multiple more requests if cancel was ignored
        TrafficRunDto afterWait = objectMapper.readValue(mockMvc.perform(get("/api/apis/runs/{runId}", runId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), TrafficRunDto.class);
        assertThat(afterWait.status()).isEqualTo(TrafficRunStatus.CANCELLED);
        assertThat(afterWait.completedRequests()).isEqualTo(completedAtCancel);
        assertThat(afterWait.completedRequests()).isLessThan(50);
    }

    @Test
    void inFlightRequestFinishesButNoFurtherRequestsAreScheduledAfterStop() throws Exception {
        blockEntered = new CountDownLatch(1);
        releaseBlock = new CountDownLatch(1);
        ApiTargetDto target = createTargetWithPath(100, 60, "/block");

        String started = mockMvc.perform(post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":10,\"intervalMillis\":100,\"concurrency\":1}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();

        assertThat(blockEntered.await(10, TimeUnit.SECONDS)).as("first request reached upstream").isTrue();
        mockMvc.perform(post("/api/apis/runs/{runId}/stop", runId)).andExpect(status().isOk());
        releaseBlock.countDown(); // let the in-flight request complete

        TrafficRunDto terminal = awaitTerminal(runId);
        assertThat(terminal.status()).isEqualTo(TrafficRunStatus.CANCELLED);
        int completedAtTerminal = terminal.completedRequests();
        // Actual behavior: JDK HttpClient cannot guarantee immediate cancellation of a blocking in-flight request.
        // The in-flight request may reach/finish at upstream, but stop prevents scheduling further requests and
        // persistence ignores samples after terminal cancellation, so terminal state/count remain stable.
        Thread.sleep(700);
        TrafficRunDto afterWait = objectMapper.readValue(mockMvc.perform(get("/api/apis/runs/{runId}", runId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), TrafficRunDto.class);
        assertThat(afterWait.status()).isEqualTo(TrafficRunStatus.CANCELLED);
        assertThat(afterWait.completedRequests()).isEqualTo(completedAtTerminal);
        assertThat(afterWait.completedRequests()).isLessThanOrEqualTo(1);
        assertThat(BLOCKED_HITS.get()).isEqualTo(1); // only the in-flight request reached upstream
        assertThat(sampleRepository.findByRunIdOrderBySampleIndexAsc(runId)).hasSize(afterWait.completedRequests());
    }

    @Test
    void concurrentCompletionCannotOverrideCancelledRun() throws Exception {
        blockEntered = new CountDownLatch(1);
        releaseBlock = new CountDownLatch(1);
        ApiTargetDto target = createTargetWithPath(100, 60, "/block");

        String started = mockMvc.perform(post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":5,\"intervalMillis\":100,\"concurrency\":1}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();
        assertThat(blockEntered.await(10, TimeUnit.SECONDS)).isTrue();
        mockMvc.perform(post("/api/apis/runs/{runId}/stop", runId)).andExpect(status().isOk());

        // Simulate a worker finishing at the same moment as cancellation.
        AtomicBoolean completedWon = new AtomicBoolean(false);
        Thread racer = new Thread(() -> {
            trafficRunPersistence.complete(runId, java.time.Instant.now());
            completedWon.set(runRepository.findById(runId).orElseThrow().getStatus() == TrafficRunStatus.COMPLETED);
        });
        racer.start();
        racer.join(2000);
        assertThat(racer.isAlive()).isFalse();
        assertThat(completedWon.get()).as("completion must not overwrite an already-cancelled run").isFalse();

        releaseBlock.countDown();
        TrafficRunDto terminal = awaitTerminal(runId);
        assertThat(terminal.status()).isEqualTo(TrafficRunStatus.CANCELLED);
        int completedAtTerminal = terminal.completedRequests();
        Thread.sleep(500);
        TrafficRunDto afterWait = objectMapper.readValue(mockMvc.perform(get("/api/apis/runs/{runId}", runId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), TrafficRunDto.class);
        assertThat(afterWait.status()).isEqualTo(TrafficRunStatus.CANCELLED);
        assertThat(afterWait.completedRequests()).isEqualTo(completedAtTerminal);
    }

    private TrafficRunDto awaitCompletion(String runId) throws Exception {
        return awaitTerminal(runId);
    }

    private TrafficRunDto awaitTerminal(String runId) throws Exception {
        for (int attempt = 0; attempt < 120; attempt++) {
            String body = mockMvc.perform(get("/api/apis/runs/{runId}", runId)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            TrafficRunDto run = objectMapper.readValue(body, TrafficRunDto.class);
            if (run.status() != TrafficRunStatus.RUNNING) return run;
            Thread.sleep(50);
        }
        throw new AssertionError("Traffic run did not reach terminal state in time");
    }

    private TrafficRunDto awaitCompletedAtLeast(String runId, int minCompleted) throws Exception {
        for (int attempt = 0; attempt < 120; attempt++) {
            String body = mockMvc.perform(get("/api/apis/runs/{runId}", runId)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            TrafficRunDto run = objectMapper.readValue(body, TrafficRunDto.class);
            if (run.completedRequests() >= minCompleted || run.status() != TrafficRunStatus.RUNNING) return run;
            Thread.sleep(50);
        }
        throw new AssertionError("Traffic run did not record enough samples in time");
    }

    private ApiTargetDto createTarget(int maxRequests, int windowSeconds) throws Exception {
        return createTargetWithPath(maxRequests, windowSeconds, "/echo");
    }

    private ApiTargetDto createTargetWithPath(int maxRequests, int windowSeconds, String path) throws Exception {
        Map<String, Object> limit = new LinkedHashMap<>();
        limit.put("algorithm", "FIXED_WINDOW"); limit.put("maxRequests", maxRequests);
        limit.put("windowSeconds", windowSeconds); limit.put("burstCapacity", maxRequests);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "Runner target"); payload.put("method", "GET"); payload.put("url", baseUrl + path);
        payload.put("headers", Map.of()); payload.put("queryParams", Map.of()); payload.put("body", null); payload.put("limit", limit);
        String body = mockMvc.perform(post("/api/apis").contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return objectMapper.readValue(body, ApiTargetDto.class);
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
    }
}
