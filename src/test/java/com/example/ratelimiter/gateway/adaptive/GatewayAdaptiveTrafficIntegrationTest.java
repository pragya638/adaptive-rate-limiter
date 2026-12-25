package com.example.ratelimiter.gateway.adaptive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.example.ratelimiter.api.ApiTargetDto;
import com.example.ratelimiter.api.ApiTargetRepository;
import com.example.ratelimiter.api.TargetRateLimiter;
import com.example.ratelimiter.gateway.ApiGatewayFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

@SpringBootTest(properties = {
        "rate-limit.client-identity.api-keys.gateway-client=gateway-secret",
        "gateway.require-client-api-key=true",
        "gateway.adaptive.enabled=true",
        "gateway.adaptive.mode=ADAPTIVE",
        "gateway.adaptive.ewma-alpha=0.5",
        "gateway.adaptive.observation-interval=1h",
        "gateway.adaptive.cooldown=0s",
        "gateway.adaptive.min-limit=1",
        "gateway.adaptive.max-limit=10",
        "gateway.adaptive.initial-limit=5",
        "gateway.adaptive.increase-step=1",
        "gateway.adaptive.decrease-step=10",
        "gateway.adaptive.decrease-factor=0.5",
        "gateway.adaptive.spike-ratio-threshold=1.5",
        "gateway.adaptive.calm-ratio-threshold=0.75",
        "gateway.adaptive.recovery-windows=3",
        "app.outbound.connect-timeout=1s",
        "app.outbound.request-timeout=2s"
})
@AutoConfigureMockMvc
class GatewayAdaptiveTrafficIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger UPSTREAM_HITS = new AtomicInteger();

    private static HttpServer server;
    private static String baseUrl;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ApiTargetRepository repository;

    @Autowired
    private TargetRateLimiter targetRateLimiter;

    @Autowired
    private GatewayAdaptiveLimiter adaptiveLimiter;

    @BeforeAll
    static void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> {
            UPSTREAM_HITS.incrementAndGet();
            write(exchange, 200, "{\"ok\":true}");
        });
        server.setExecutor(Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopStubServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @BeforeEach
    void cleanState() {
        repository.deleteAll();
        UPSTREAM_HITS.set(0);
    }

    @Test
    void ewmaDecisionChangesTheLimitEnforcedByRealGatewayRequests() throws Exception {
        ApiTargetDto target = createTarget();
        targetRateLimiter.reset(target.id());
        adaptiveLimiter.reset(target.id());

        long t0 = System.currentTimeMillis();
        assertThat(adaptiveLimiter.effectiveLimit(target.id(), 10)).isEqualTo(5);

        record(target.id(), 5);
        adaptiveLimiter.evaluateAt(t0 + 1000L);
        record(target.id(), 20);
        adaptiveLimiter.evaluateAt(t0 + 2000L);

        assertThat(adaptiveLimiter.effectiveLimit(target.id(), 10)).isEqualTo(3);

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isOk())
                .andExpect(header().string(ApiGatewayFilter.HEADER_LIMIT, "3"))
                .andExpect(header().string(ApiGatewayFilter.HEADER_REMAINING, "2"));

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/gateway/{id}", target.id())
                            .header("X-Client-Id", "gateway-client")
                            .header("X-API-Key", "gateway-secret"))
                    .andExpect(status().isOk());
        }
        assertThat(UPSTREAM_HITS.get()).isEqualTo(3);

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(ApiGatewayFilter.HEADER_LIMIT, "3"))
                .andExpect(header().string(ApiGatewayFilter.HEADER_REMAINING, "0"))
                .andExpect(header().string(ApiGatewayFilter.HEADER_GATEWAY_ERROR, "gateway-rate-limited"));

        assertThat(UPSTREAM_HITS.get()).isEqualTo(3);

        mockMvc.perform(get("/api/gateway/adaptive"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.mode").value("ADAPTIVE"))
                .andExpect(jsonPath("$.targets[0].targetId").value(target.id()))
                .andExpect(jsonPath("$.targets[0].currentLimit").value(3))
                .andExpect(jsonPath("$.targets[0].trend").value("RISING"))
                .andExpect(jsonPath("$.targets[0].lastDecision").value("DECREASE_LIMIT"))
                .andExpect(jsonPath("$.recentDecisions[0].previousLimit").value(5))
                .andExpect(jsonPath("$.recentDecisions[0].newLimit").value(3))
                .andExpect(jsonPath("$.recentDecisions[0].reason").isNotEmpty());
    }

    private void record(long targetId, int requests) {
        for (int i = 0; i < requests; i++) {
            adaptiveLimiter.recordRequest(targetId, 10);
        }
    }

    private ApiTargetDto createTarget() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "Adaptive echo");
        payload.put("method", "GET");
        payload.put("url", baseUrl + "/echo");
        payload.put("headers", Map.of());
        payload.put("queryParams", Map.of());
        payload.put("body", null);
        payload.put("limit", Map.of(
                "algorithm", "FIXED_WINDOW",
                "maxRequests", 10,
                "windowSeconds", 60,
                "burstCapacity", 10));

        MvcResult result = mockMvc.perform(post("/api/apis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readValue(result.getResponse().getContentAsString(), ApiTargetDto.class);
    }

    private static void write(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
