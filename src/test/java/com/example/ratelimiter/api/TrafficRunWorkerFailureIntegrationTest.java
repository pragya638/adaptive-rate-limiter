package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TrafficRunWorkerFailureIntegrationTest {

    private static HttpServer server;
    private static String baseUrl;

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

    @MockitoBean
    private GatewayReplayClient replayClient;

    @BeforeAll
    static void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> writeJson(exchange, 200, "{\"ok\":true}"));
        server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopStubServer() { if (server != null) server.stop(0); }

    @BeforeEach
    void cleanState() { sampleRepository.deleteAll(); runRepository.deleteAll(); repository.deleteAll(); }

    @Test
    void unexpectedWorkerExceptionFailsRunAndDoesNotLeaveItRunning() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch firstCall = new CountDownLatch(1);
        doAnswer(inv -> {
            calls.incrementAndGet();
            firstCall.countDown();
            throw new RuntimeException("injected replay failure");
        }).when(replayClient).send(anyLong(), any(TargetMethod.class), any());

        ApiTargetDto target = createTarget(10, 60);
        String started = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":5,\"intervalMillis\":100,\"concurrency\":1}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();

        assertThat(firstCall.await(10, TimeUnit.SECONDS)).as("worker called replay client").isTrue();
        TrafficRunDto terminal = awaitTerminal(runId);

        assertThat(terminal.status()).isEqualTo(TrafficRunStatus.FAILED);
        assertThat(terminal.error()).contains("Traffic run failed");
        assertThat(terminal.completedRequests()).isLessThan(5);

        int callsAtTerminal = calls.get();
        int completedAtTerminal = terminal.completedRequests();
        Thread.sleep(500);
        TrafficRunDto afterWait = getRun(runId);
        assertThat(afterWait.status()).isEqualTo(TrafficRunStatus.FAILED);
        assertThat(afterWait.completedRequests()).isEqualTo(completedAtTerminal);
        assertThat(calls.get()).as("no additional replay requests after terminal failure").isEqualTo(callsAtTerminal);
        assertThat(runRepository.findById(runId).orElseThrow().getStatus()).isEqualTo(TrafficRunStatus.FAILED);
    }

    private TrafficRunDto awaitTerminal(String runId) throws Exception {
        for (int attempt = 0; attempt < 120; attempt++) {
            TrafficRunDto run = getRun(runId);
            if (run.status() != TrafficRunStatus.RUNNING) return run;
            Thread.sleep(50);
        }
        throw new AssertionError("Traffic run did not reach terminal state in time: " + getRun(runId));
    }

    private TrafficRunDto getRun(String runId) throws Exception {
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/apis/runs/{runId}", runId))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readValue(body, TrafficRunDto.class);
    }

    private ApiTargetDto createTarget(int maxRequests, int windowSeconds) throws Exception {
        Map<String, Object> limit = new LinkedHashMap<>();
        limit.put("algorithm", "FIXED_WINDOW"); limit.put("maxRequests", maxRequests);
        limit.put("windowSeconds", windowSeconds); limit.put("burstCapacity", maxRequests);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "Runner target"); payload.put("method", "GET"); payload.put("url", baseUrl + "/echo");
        payload.put("headers", Map.of()); payload.put("queryParams", Map.of()); payload.put("body", null); payload.put("limit", limit);
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/apis").contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(payload)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated()).andReturn().getResponse().getContentAsString();
        return objectMapper.readValue(body, ApiTargetDto.class);
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
    }
}
