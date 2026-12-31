package com.example.ratelimiter.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.example.ratelimiter.api.ApiTargetDto;
import com.example.ratelimiter.api.ApiTargetRepository;
import com.example.ratelimiter.api.TargetRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

@SpringBootTest(properties = {
        "rate-limit.client-identity.api-keys.gateway-client=gateway-secret",
        "rate-limit.client-identity.api-keys.second-client=second-secret",
        "gateway.require-client-api-key=true",
        "app.outbound.connect-timeout=1s",
        "app.outbound.request-timeout=2s"
})
@AutoConfigureMockMvc
class ApiGatewayIntegrationTest {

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

    @BeforeAll
    static void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> {
            UPSTREAM_HITS.incrementAndGet();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("method", exchange.getRequestMethod());
            payload.put("path", exchange.getRequestURI().getPath());
            payload.put("query", exchange.getRequestURI().getRawQuery());
            payload.put("clientId", exchange.getRequestHeaders().getFirst("X-Client-Id"));
            payload.put("apiKey", exchange.getRequestHeaders().getFirst("X-API-Key"));
            payload.put("authorization", exchange.getRequestHeaders().getFirst("Authorization"));
            payload.put("contentType", exchange.getRequestHeaders().getFirst("Content-Type"));
            payload.put("body", readBody(exchange));
            write(exchange, 200, "application/json", JSON.writeValueAsBytes(payload));
        });
        server.createContext("/notfound", exchange -> {
            UPSTREAM_HITS.incrementAndGet();
            write(exchange, 404, "application/json", "{\"error\":\"missing\"}".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/error", exchange -> {
            UPSTREAM_HITS.incrementAndGet();
            write(exchange, 500, "application/json", "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/rate-limited", exchange -> {
            UPSTREAM_HITS.incrementAndGet();
            exchange.getResponseHeaders().add("Retry-After", "7");
            write(exchange, 429, "application/json", "{\"error\":\"slow down\"}".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/upstream-rate-limit-headers", exchange -> {
            UPSTREAM_HITS.incrementAndGet();
            exchange.getResponseHeaders().add("X-RateLimit-Limit", "3600000");
            exchange.getResponseHeaders().add("X-RateLimit-Remaining", "3599999");
            exchange.getResponseHeaders().add("X-RateLimit-Reset", "1790812826");
            exchange.getResponseHeaders().add("Retry-After", "7");
            write(exchange, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/slow", exchange -> {
            UPSTREAM_HITS.incrementAndGet();
            try {
                Thread.sleep(4000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            write(exchange, 200, "text/plain", "late".getBytes(StandardCharsets.UTF_8));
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
    @DisplayName("Forwards a GET, appends the path and merges query parameters")
    void forwardsGetWithPathSuffixAndQuery() throws Exception {
        ApiTargetDto target = createTarget("Echo", "GET", "/echo", Map.of("Authorization", "Bearer upstream-secret"),
                Map.of("page", "2"), "FIXED_WINDOW", 10, 60, 10);

        mockMvc.perform(get("/gateway/{id}/extra", target.id())
                        .queryParam("foo", "bar")
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isOk())
                .andExpect(header().string(ApiGatewayFilter.HEADER_TARGET_ID, String.valueOf(target.id())))
                .andExpect(header().string(ApiGatewayFilter.HEADER_UPSTREAM_STATUS, "200"))
                .andExpect(header().string(ApiGatewayFilter.HEADER_LIMIT, "10"))
                .andExpect(jsonPath("$.method").value("GET"))
                .andExpect(jsonPath("$.path").value("/echo/extra"))
                .andExpect(jsonPath("$.query").value(org.hamcrest.Matchers.containsString("page=2")))
                .andExpect(jsonPath("$.query").value(org.hamcrest.Matchers.containsString("foo=bar")))
                .andExpect(jsonPath("$.authorization").value("Bearer upstream-secret"))
                .andExpect(jsonPath("$.clientId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.apiKey").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    @DisplayName("Forwards HEAD without a body or a target-method parse error")
    void forwardsHeadRequests() throws Exception {
        ApiTargetDto target = createTarget("Echo", "GET", "/echo", Map.of(),
                Map.of(), "FIXED_WINDOW", 10, 60, 10);

        mockMvc.perform(request(HttpMethod.HEAD, "/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isOk())
                .andExpect(header().string(ApiGatewayFilter.HEADER_UPSTREAM_STATUS, "200"))
                .andExpect(header().string(ApiGatewayFilter.HEADER_LIMIT, "10"));

        assertThat(UPSTREAM_HITS.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Forwards POST/PUT/PATCH bodies upstream")
    void forwardsBodiesForWriteMethods() throws Exception {
        ApiTargetDto target = createTarget("Echo", "POST", "/echo", Map.of(),
                Map.of(), "FIXED_WINDOW", 10, 60, 10);

        mockMvc.perform(post("/gateway/{id}", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hello\":\"world\"}")
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.method").value("POST"))
                .andExpect(jsonPath("$.body").value("{\"hello\":\"world\"}"));

        mockMvc.perform(patch("/gateway/{id}", target.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patched\":true}")
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.method").value("PATCH"))
                .andExpect(jsonPath("$.body").value("{\"patched\":true}"));
    }

    @Test
    @DisplayName("Enforces the target limit, emits headers, and never reaches upstream when rejected")
    void enforcesLimitAndStopsUpstreamTraffic() throws Exception {
        ApiTargetDto target = createTarget("Limited", "GET", "/echo", Map.of(),
                Map.of(), "FIXED_WINDOW", 2, 60, 2);

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/gateway/{id}", target.id())
                            .header("X-Client-Id", "gateway-client")
                            .header("X-API-Key", "gateway-secret"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(ApiGatewayFilter.HEADER_REMAINING, String.valueOf(1 - i)));
        }
        assertThat(UPSTREAM_HITS.get()).isEqualTo(2);

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(ApiGatewayFilter.HEADER_LIMIT, "2"))
                .andExpect(header().string(ApiGatewayFilter.HEADER_REMAINING, "0"))
                .andExpect(header().exists(ApiGatewayFilter.HEADER_RESET))
                .andExpect(header().exists(ApiGatewayFilter.HEADER_RETRY_AFTER))
                .andExpect(header().string(ApiGatewayFilter.HEADER_GATEWAY_ERROR, "gateway-rate-limited"))
                .andExpect(header().doesNotExist(ApiGatewayFilter.HEADER_UPSTREAM_STATUS))
                .andExpect(jsonPath("$.status").value(429));

        assertThat(UPSTREAM_HITS.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("Each client gets an independent budget")
    void isolatesClients() throws Exception {
        ApiTargetDto target = createTarget("Isolated", "GET", "/echo", Map.of(),
                Map.of(), "FIXED_WINDOW", 1, 60, 1);

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isTooManyRequests());

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "second-client")
                        .header("X-API-Key", "second-secret"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Rejects missing or invalid credentials before forwarding")
    void rejectsInvalidCredentials() throws Exception {
        ApiTargetDto target = createTarget("Auth", "GET", "/echo", Map.of(),
                Map.of(), "FIXED_WINDOW", 10, 60, 10);

        mockMvc.perform(get("/gateway/{id}", target.id()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "wrong"))
                .andExpect(status().isUnauthorized());

        assertThat(UPSTREAM_HITS.get()).isZero();
    }

    @Test
    @DisplayName("Relays upstream 404, 429 and 500 while distinguishing upstream 429 from gateway 429")
    void relaysUpstreamStatuses() throws Exception {
        ApiTargetDto notFound = createTarget("Missing", "GET", "/notfound", Map.of(),
                Map.of(), "FIXED_WINDOW", 10, 60, 10);
        mockMvc.perform(get("/gateway/{id}", notFound.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isNotFound())
                .andExpect(header().string(ApiGatewayFilter.HEADER_UPSTREAM_STATUS, "404"))
                .andExpect(header().doesNotExist(ApiGatewayFilter.HEADER_GATEWAY_ERROR));

        ApiTargetDto limited = createTarget("Upstream 429", "GET", "/rate-limited", Map.of(),
                Map.of(), "FIXED_WINDOW", 10, 60, 10);
        mockMvc.perform(get("/gateway/{id}", limited.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(ApiGatewayFilter.HEADER_UPSTREAM_STATUS, "429"))
                .andExpect(header().string(ApiGatewayFilter.HEADER_GATEWAY_ERROR, "upstream-rate-limited"))
                .andExpect(header().doesNotExist("Retry-After"));

        ApiTargetDto failing = createTarget("Upstream 500", "GET", "/error", Map.of(),
                Map.of(), "FIXED_WINDOW", 10, 60, 10);
        mockMvc.perform(get("/gateway/{id}", failing.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(ApiGatewayFilter.HEADER_UPSTREAM_STATUS, "500"));
    }

    @Test
    @DisplayName("Drops upstream rate-limit headers so gateway headers stay single-valued")
    void dropsUpstreamRateLimitHeaders() throws Exception {
        ApiTargetDto target = createTarget("Upstream Rate Limit Headers", "GET",
                "/upstream-rate-limit-headers", Map.of(), Map.of(), "FIXED_WINDOW", 10, 60, 10);

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Retry-After"))
                .andExpect(result -> {
                    assertThat(result.getResponse().getHeaders("X-RateLimit-Limit")).containsExactly("10");
                    assertThat(result.getResponse().getHeaders("X-RateLimit-Remaining")).containsExactly("9");
                    assertThat(result.getResponse().getHeaders("X-RateLimit-Reset")).hasSize(1);
                });
    }

    @Test
    @DisplayName("Surfaces an upstream timeout as a gateway 502")
    void surfacesTimeout() throws Exception {
        ApiTargetDto target = createTarget("Slow", "GET", "/slow", Map.of(),
                Map.of(), "FIXED_WINDOW", 10, 60, 10);

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isBadGateway())
                .andExpect(header().string(ApiGatewayFilter.HEADER_GATEWAY_ERROR, "upstream-unreachable"))
                .andExpect(jsonPath("$.status").value(502));
    }

    @Test
    @DisplayName("Surfaces a refused connection as a gateway 502")
    void surfacesConnectionRefused() throws Exception {
        int deadPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }
        ApiTargetDto target = createTargetUrl("Refused", "GET", "http://127.0.0.1:" + deadPort + "/",
                Map.of(), Map.of(), "FIXED_WINDOW", 10, 60, 10);

        mockMvc.perform(get("/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isBadGateway())
                .andExpect(header().string(ApiGatewayFilter.HEADER_GATEWAY_ERROR, "upstream-unreachable"));
    }

    @Test
    @DisplayName("Blocks path traversal, unknown targets and unsupported methods")
    void blocksUnsafeRequests() throws Exception {
        ApiTargetDto target = createTarget("Safety", "GET", "/echo", Map.of(),
                Map.of(), "FIXED_WINDOW", 10, 60, 10);

        mockMvc.perform(get("/gateway/{id}/../../etc/passwd", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/gateway/not-a-number")
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/gateway/999999")
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isNotFound());

        mockMvc.perform(request(HttpMethod.TRACE, "/gateway/{id}", target.id())
                        .header("X-Client-Id", "gateway-client")
                        .header("X-API-Key", "gateway-secret"))
                .andExpect(status().isMethodNotAllowed());

        assertThat(UPSTREAM_HITS.get()).isZero();
    }

    private ApiTargetDto createTarget(String name, String method, String path,
            Map<String, String> headers, Map<String, String> queryParams,
            String algorithm, int maxRequests, int windowSeconds, int burst) throws Exception {
        return createTargetUrl(name, method, baseUrl + path, headers, queryParams,
                algorithm, maxRequests, windowSeconds, burst);
    }

    private ApiTargetDto createTargetUrl(String name, String method, String url,
            Map<String, String> headers, Map<String, String> queryParams,
            String algorithm, int maxRequests, int windowSeconds, int burst) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("method", method);
        payload.put("url", url);
        payload.put("headers", headers);
        payload.put("queryParams", queryParams);
        payload.put("body", null);
        payload.put("limit", Map.of(
                "algorithm", algorithm,
                "maxRequests", maxRequests,
                "windowSeconds", windowSeconds,
                "burstCapacity", burst));

        MvcResult result = mockMvc.perform(post("/api/apis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        ApiTargetDto created = objectMapper.readValue(
                result.getResponse().getContentAsString(), ApiTargetDto.class);
        targetRateLimiter.reset(created.id());
        return created;
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void write(HttpExchange exchange, int status, String contentType, byte[] bytes)
            throws IOException {
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
