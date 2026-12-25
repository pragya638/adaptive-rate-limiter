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
class GatewayReplayAuthFailureIntegrationTest {

    private static HttpServer server;
    private static String baseUrl;
    private static final AtomicInteger HITS = new AtomicInteger();

    @DynamicPropertySource
    static void replayProps(DynamicPropertyRegistry registry) {
        registry.add("gateway.replay.api-key", () -> "wrong-key"); // client sends wrong key
        registry.add("rate-limit.client-identity.api-keys.traffic-replay", () -> "real-key");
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
    @AfterAll static void stopStubServer() { if (server != null) server.stop(0); }
    @BeforeEach void cleanState() { sampleRepository.deleteAll(); runRepository.deleteAll(); repository.deleteAll(); HITS.set(0); }

    @Test
    void invalidReplayApiKeyProducesPersistedAuthenticationFailure() throws Exception {
        ApiTargetDto target = createTarget(10, 60);
        String started = mockMvc.perform(post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":1,\"intervalMillis\":100}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();
        TrafficRunDto run = awaitCompletion(runId);

        assertThat(HITS.get()).isZero(); // never reached upstream
        assertThat(run.samples()).hasSize(1);
        TrafficRunSampleDto s = run.samples().get(0);
        assertThat(s.allowed()).isFalse();
        assertThat(s.outcome()).isEqualTo(TrafficRunOutcome.AUTHENTICATION_FAILED);
        assertThat(s.status()).isEqualTo(401);
        assertThat(s.source()).isEqualTo(TrafficSource.PROFILE_SIMULATION);

        var persisted = sampleRepository.findByRunIdOrderBySampleIndexAsc(runId).get(0).toDto();
        assertThat(persisted.outcome()).isEqualTo(TrafficRunOutcome.AUTHENTICATION_FAILED);
        assertThat(persisted.status()).isEqualTo(401);
    }

    private TrafficRunDto awaitCompletion(String runId) throws Exception {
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
