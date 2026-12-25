package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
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
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class GatewayReplayIntegrationTest {

    private static HttpServer server;
    private static String baseUrl;
    private static final AtomicInteger HITS = new AtomicInteger();
    private static volatile int UPSTREAM_STATUS = 200;
    private static volatile String UPSTREAM_BODY = "{\"ok\":true}";

    @DynamicPropertySource
    static void replayProps(DynamicPropertyRegistry registry) {
        registry.add("gateway.replay.api-key", () -> "test-replay-key");
        registry.add("rate-limit.client-identity.api-keys.traffic-replay", () -> "test-replay-key");
        registry.add("rate-limit.client-identity.api-keys.dataset-replay", () -> "dataset-key");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ApiTargetRepository repository;
    @Autowired private TrafficRunRepository runRepository;
    @Autowired private TrafficRunSampleRepository sampleRepository;

    @BeforeAll
    static void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> {
            HITS.incrementAndGet();
            exchange.getResponseHeaders().add("X-Gateway-Traffic-Source", "DATASET_REPLAY");
            exchange.getResponseHeaders().add("X-Gateway-Error", "gateway-rate-limited");
            exchange.getResponseHeaders().add("X-Gateway-Upstream-Status", "999");
            exchange.getResponseHeaders().add("X-Upstream-Legit", "keep-me");
            writeJson(exchange, UPSTREAM_STATUS, UPSTREAM_BODY);
        });
        server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopStubServer() { if (server != null) server.stop(0); }

    @BeforeEach
    void cleanState() { sampleRepository.deleteAll(); runRepository.deleteAll(); repository.deleteAll(); HITS.set(0); UPSTREAM_STATUS = 200; UPSTREAM_BODY = "{\"ok\":true}"; }

    @Test
    void replayGoesThroughGateway_enforcesRateLimit_andStoresTrustedSourceAndOutcomes() throws Exception {
        ApiTargetDto target = createTarget(1, 60);
        TrafficRunDto run = startAndAwait(target.id(), "{\"mode\":\"STATIC\",\"pattern\":\"NORMAL\",\"requestCount\":3,\"concurrency\":1,\"intervalMillis\":100}");

        assertThat(run.status()).isEqualTo(TrafficRunStatus.COMPLETED);
        assertThat(run.completedRequests()).isEqualTo(3);
        assertThat(run.allowedRequests()).isEqualTo(1);
        assertThat(run.rejectedRequests()).isEqualTo(2);
        assertThat(HITS.get()).isEqualTo(1); // rejected never reached upstream
        assertThat(run.source()).isEqualTo(TrafficSource.PROFILE_SIMULATION);
        assertThat(run.samples()).hasSize(3);
        assertThat(run.samples().get(0).source()).isEqualTo(TrafficSource.PROFILE_SIMULATION);
        assertThat(run.samples().get(0).outcome()).isEqualTo(TrafficRunOutcome.UPSTREAM_SUCCESS);
        assertThat(run.samples().get(0).status()).isEqualTo(200);
        // upstream tried to spoof gateway-owned headers; they must not affect persisted truth
        assertThat(run.samples().get(0).source()).isNotEqualTo(TrafficSource.DATASET_REPLAY);
        assertThat(run.samples().get(1).outcome()).isEqualTo(TrafficRunOutcome.GATEWAY_RATE_LIMITED);
        assertThat(run.samples().get(1).status()).isEqualTo(429);
        assertThat(run.samples().get(2).outcome()).isEqualTo(TrafficRunOutcome.GATEWAY_RATE_LIMITED);
        // persisted records (not just transient DTO)
        var persisted = sampleRepository.findByRunIdOrderBySampleIndexAsc(run.id());
        assertThat(persisted).hasSize(3);
        assertThat(persisted.get(0).toDto().outcome()).isEqualTo(TrafficRunOutcome.UPSTREAM_SUCCESS);
        assertThat(persisted.get(1).toDto().outcome()).isEqualTo(TrafficRunOutcome.GATEWAY_RATE_LIMITED);
    }

    @Test
    void upstream429And5xxArePersistedAsDistinctOutcomes() throws Exception {
        UPSTREAM_STATUS = 429;
        ApiTargetDto t429 = createTarget(10, 60);
        TrafficRunDto run429 = startAndAwait(t429.id(), "{\"requestCount\":1,\"intervalMillis\":100}");
        assertThat(run429.samples().get(0).outcome()).isEqualTo(TrafficRunOutcome.UPSTREAM_RATE_LIMITED);
        assertThat(run429.samples().get(0).status()).isEqualTo(429);
        assertThat(run429.samples().get(0).allowed()).isTrue();

        UPSTREAM_STATUS = 503; UPSTREAM_BODY = "{\"error\":\"down\"}";
        ApiTargetDto t5 = createTarget(10, 60);
        TrafficRunDto run5 = startAndAwait(t5.id(), "{\"requestCount\":1,\"intervalMillis\":100}");
        assertThat(run5.samples().get(0).outcome()).isEqualTo(TrafficRunOutcome.UPSTREAM_SERVER_ERROR);
        assertThat(run5.samples().get(0).status()).isEqualTo(503);
    }

    @Test
    void authAndSourceMappingAreServerSideAndSpoofResistant() throws Exception {
        ApiTargetDto target = createTarget(5, 60);

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "phase1-test")
                        .header("X-Gateway-Traffic-Source", "DATASET_REPLAY"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getHeader("X-Gateway-Traffic-Source")).isEqualTo("LIVE_EXTERNAL_CLIENT"));

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "unknown-client")
                        .header("X-API-Key", "nope"))
                .andExpect(status().isUnauthorized());

        // unmapped identity cannot acquire privileged replay source
        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "phase1-test"))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    assertThat(result.getResponse().getHeader("X-Gateway-Traffic-Source")).isEqualTo("LIVE_EXTERNAL_CLIENT");
                    assertThat(result.getResponse().getHeader("X-Gateway-Upstream-Status")).isEqualTo("200");
                    assertThat(result.getResponse().getHeader("X-Gateway-Error")).isNull();
                    assertThat(result.getResponse().getHeader("X-Upstream-Legit")).isEqualTo("keep-me");
                    // forged gateway-owned upstream headers must never be relayed
                    assertThat(result.getResponse().getHeader("X-Gateway-Target-Id")).isEqualTo(String.valueOf(target.id()));
                });

        // dataset-replay identity resolves to DATASET_REPLAY only when authenticated server-side
        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "dataset-replay")
                        .header("X-API-Key", "wrong"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "dataset-replay")
                        .header("X-API-Key", "dataset-key"))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    assertThat(result.getResponse().getHeader("X-Gateway-Traffic-Source")).isEqualTo("DATASET_REPLAY");
                    assertThat(result.getResponse().getHeader("X-Gateway-Upstream-Status")).isEqualTo("200");
                    assertThat(result.getResponse().getHeader("X-Gateway-Error")).isNull();
                    assertThat(result.getResponse().getHeader("X-Upstream-Legit")).isEqualTo("keep-me");
                });

        // configured replay identity authenticates and is mapped server-side
        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "traffic-replay")
                        .header("X-API-Key", "test-replay-key"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getHeader("X-Gateway-Traffic-Source")).isEqualTo("PROFILE_SIMULATION"));
    }

    private TrafficRunDto startAndAwait(Long targetId, String body) throws Exception {
        String started = mockMvc.perform(post("/api/apis/{id}/runs", targetId).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();
        for (int attempt = 0; attempt < 120; attempt++) {
            String got = mockMvc.perform(get("/api/apis/runs/{runId}", runId)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            TrafficRunDto run = objectMapper.readValue(got, TrafficRunDto.class);
            if (run.status() != TrafficRunStatus.RUNNING) return run;
            Thread.sleep(50);
        }
        throw new AssertionError("Traffic run did not complete in time");
    }

    private ApiTargetDto createTarget(int maxRequests, int windowSeconds) throws Exception {
        Map<String, Object> limit = new LinkedHashMap<>();
        limit.put("algorithm", "FIXED_WINDOW"); limit.put("maxRequests", maxRequests);
        limit.put("windowSeconds", windowSeconds); limit.put("burstCapacity", maxRequests);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "Runner target"); payload.put("method", "GET"); payload.put("url", baseUrl + "/echo");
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
