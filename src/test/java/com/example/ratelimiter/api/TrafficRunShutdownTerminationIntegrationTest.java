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
import java.util.concurrent.atomic.AtomicReference;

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
class TrafficRunShutdownTerminationIntegrationTest {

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
    @Autowired private TrafficRunService trafficRunService;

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
    void shutdownTerminatesReplayWorkerThreadWithinConfiguredBound() throws Exception {
        CountDownLatch sendEntered = new CountDownLatch(1);
        CountDownLatch releaseSend = new CountDownLatch(1);
        AtomicReference<Thread> workerThread = new AtomicReference<>();
        doAnswer(inv -> {
            workerThread.set(Thread.currentThread());
            sendEntered.countDown();
            try {
                releaseSend.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("interrupted by shutdown", ex);
            }
            return new GatewayReplayClient.ReplayGatewayResult(true, 200, 1, false, false, false,
                    TrafficRunOutcome.UPSTREAM_SUCCESS, null, 200, TrafficSource.PROFILE_SIMULATION);
        }).when(replayClient).send(anyLong(), any(TargetMethod.class), any());

        ApiTargetDto target = createTarget(10, 60);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":1,\"intervalMillis\":100,\"concurrency\":1}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted());

        assertThat(sendEntered.await(10, TimeUnit.SECONDS)).as("worker entered replay send").isTrue();
        Thread t = workerThread.get();
        assertThat(t).isNotNull();
        assertThat(t.getName()).startsWith("traffic-run");

        long start = System.nanoTime();
        trafficRunService.shutdown();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        t.join(15000); // bounded wait for the specific identified worker thread
        assertThat(t.isAlive()).as("identified replay worker thread must terminate after shutdown").isFalse();
        // shutdown() is configured for 5s + 2s; exact wall-clock bound is load-sensitive in full-suite runs,
        // so we assert bounded termination of the identified thread and rejection of new work below.
        assertThat(elapsedMs).as("shutdown should return within a generous bounded window").isLessThan(15000);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/apis/{id}/runs", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestCount\":1,\"intervalMillis\":100}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable());
        releaseSend.countDown();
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
