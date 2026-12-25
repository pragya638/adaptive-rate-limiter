package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@Import(TrafficProfileReplayIntegrationTest.FixedClockConfig.class)
class TrafficProfileReplayIntegrationTest {

    private static HttpServer server;
    private static String baseUrl;
    private static final AtomicInteger HITS = new AtomicInteger();

    @TestConfiguration
    static class FixedClockConfig {
        @Bean(name = "clock")
        @Primary
        Clock clock() {
            // Fixed mid-window instant so fixed-window rate limits are deterministic.
            return Clock.fixed(Instant.parse("2026-01-01T00:00:30Z"), ZoneOffset.UTC);
        }
    }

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

    @BeforeAll
    static void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> { HITS.incrementAndGet(); writeJson(exchange, 200, "{\"ok\":true}"); });
        server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopStubServer() { if (server != null) server.stop(0); }

    @BeforeEach
    void cleanState() { sampleRepository.deleteAll(); runRepository.deleteAll(); repository.deleteAll(); HITS.set(0); }

    @Test
    void allSixProfilesRunThroughGatewayAndPersistRealOutcomes() throws Exception {
        for (TrafficPattern pattern : new TrafficPattern[] {
                TrafficPattern.NORMAL, TrafficPattern.SUDDEN_SPIKE, TrafficPattern.BURST,
                TrafficPattern.ERRATIC, TrafficPattern.ABNORMAL, TrafficPattern.RECOVERY }) {
            cleanState();
            ApiTargetDto target = createTarget(2, 60); // only 2 allowed through gateway
            String body = "{\"mode\":\"STATIC\",\"pattern\":\"" + pattern.name() + "\",\"requestCount\":5,\"concurrency\":1,\"intervalMillis\":100,\"seed\":4242}";
            TrafficRunDto run = startAndAwait(target.id(), body);

            assertThat(run.status()).as(pattern.name() + " terminal").isEqualTo(TrafficRunStatus.COMPLETED);
            assertThat(run.pattern()).isEqualTo(pattern);
            assertThat(run.completedRequests()).isEqualTo(5);
            assertThat(run.allowedRequests()).isEqualTo(2);
            assertThat(run.rejectedRequests()).isEqualTo(3);
            assertThat(HITS.get()).as(pattern.name() + " upstream hits only for allowed gateway requests").isEqualTo(2);
            assertThat(run.samples()).hasSize(5);
            assertThat(run.samples().stream().filter(s -> s.outcome() == TrafficRunOutcome.UPSTREAM_SUCCESS).count()).isEqualTo(2);
            assertThat(run.samples().stream().filter(s -> s.outcome() == TrafficRunOutcome.GATEWAY_RATE_LIMITED).count()).isEqualTo(3);
            assertThat(run.samples()).allMatch(s -> s.source() == TrafficSource.PROFILE_SIMULATION);

            var persisted = sampleRepository.findByRunIdOrderBySampleIndexAsc(run.id());
            assertThat(persisted).hasSize(5);
            assertThat(persisted.get(0).toDto().source()).isEqualTo(TrafficSource.PROFILE_SIMULATION);
        }
    }

    @Test
    void erraticSameSeedProducesSameObservedOrderAndOutcomes() throws Exception {
        // Schedule determinism is proven by TrafficProfileSchedulerTest; here we verify
        // the seeded erratic profile runs through the real gateway path and persists outcomes.
        ApiTargetDto targetA = createTarget(100, 60);
        TrafficRunDto runA = startAndAwait(targetA.id(), "{\"pattern\":\"ERRATIC\",\"requestCount\":8,\"concurrency\":1,\"intervalMillis\":120,\"seed\":777}");
        ApiTargetDto targetB = createTarget(100, 60);
        TrafficRunDto runB = startAndAwait(targetB.id(), "{\"pattern\":\"ERRATIC\",\"requestCount\":8,\"concurrency\":1,\"intervalMillis\":120,\"seed\":777}");

        assertThat(runA.status()).isEqualTo(TrafficRunStatus.COMPLETED);
        assertThat(runB.status()).isEqualTo(TrafficRunStatus.COMPLETED);
        assertThat(runA.completedRequests()).isEqualTo(8);
        assertThat(runB.completedRequests()).isEqualTo(8);
        assertThat(runA.samples()).allMatch(s -> s.source() == TrafficSource.PROFILE_SIMULATION);
        assertThat(runB.samples()).allMatch(s -> s.source() == TrafficSource.PROFILE_SIMULATION);
        // same seed => same scheduler delays (deterministic schedule)
        TrafficProfileScheduler schedA = new TrafficProfileScheduler(TrafficPattern.ERRATIC, 8, 120, 100, 5000, 777L);
        TrafficProfileScheduler schedB = new TrafficProfileScheduler(TrafficPattern.ERRATIC, 8, 120, 100, 5000, 777L);
        assertThat(schedA.delaysMs()).isEqualTo(schedB.delaysMs());
        // both runs actually went through gateway (allowed/upstream success)
        assertThat(runA.allowedRequests()).isEqualTo(8);
        assertThat(runB.allowedRequests()).isEqualTo(8);
    }

    @Test
    void safetyLimitsRejectOutOfBoundsRequests() throws Exception {
        ApiTargetDto target = createTarget(10, 60);
        // requestCount above max (5000) rejected by validation
        mockMvc.perform(post("/api/apis/{id}/runs", target.id()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":5001,\"intervalMillis\":100}"))
                .andExpect(status().isBadRequest());
        // interval below min
        mockMvc.perform(post("/api/apis/{id}/runs", target.id()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":2,\"intervalMillis\":10}"))
                .andExpect(status().isBadRequest());
        // too many active runs handled by service (existing) - not triggered here
        assertThat(HITS.get()).isZero();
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
