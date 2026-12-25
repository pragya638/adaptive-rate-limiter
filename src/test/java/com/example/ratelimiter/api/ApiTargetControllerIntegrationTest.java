package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

@SpringBootTest
@AutoConfigureMockMvc
class ApiTargetControllerIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static HttpServer server;
    private static String baseUrl;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ApiTargetRepository repository;

    @Autowired
    private SecretCipher cipher;

    @BeforeAll
    static void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("method", exchange.getRequestMethod());
            payload.put("authorization", exchange.getRequestHeaders().getFirst("Authorization"));
            payload.put("query", exchange.getRequestURI().getRawQuery());
            payload.put("body", readBody(exchange));
            writeJson(exchange, 200, JSON.writeValueAsString(payload));
        });
        server.createContext("/rate-limited", exchange ->
                writeJson(exchange, 429, "{\"error\":\"slow down\"}"));
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/final");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/final", exchange ->
                writeJson(exchange, 200, "{\"final\":true}"));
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
    void cleanDatabase() {
        repository.deleteAll();
    }

    @Test
    void createsTargetsWithEncryptedMaskedHeadersAndKeepsSecretOnUpdate() throws Exception {
        ApiTargetDto created = createTarget(
                "Payments sandbox", "GET", "/echo",
                Map.of("Authorization", "Bearer super-secret-token"));

        assertThat(created.id()).isNotNull();
        assertThat(created.headers())
                .containsEntry("Authorization", ApiTargetRequest.MASKED_SECRET);

        String encrypted = repository.findById(created.id()).orElseThrow().getEncryptedHeaders();
        assertThat(encrypted).doesNotContain("super-secret-token");
        assertThat(cipher.decrypt(encrypted)).contains("super-secret-token");

        mockMvc.perform(get("/api/apis"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].headers.Authorization")
                        .value(ApiTargetRequest.MASKED_SECRET))
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("super-secret-token"));

        Map<String, Object> update = payload(
                "Payments sandbox renamed", "GET",
                Map.of("Authorization", ApiTargetRequest.MASKED_SECRET),
                Map.of(), null);
        mockMvc.perform(put("/api/apis/{id}", created.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(update)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Payments sandbox renamed"))
                .andExpect(jsonPath("$.headers.Authorization")
                        .value(ApiTargetRequest.MASKED_SECRET));

        String reEncrypted = repository.findById(created.id()).orElseThrow().getEncryptedHeaders();
        assertThat(cipher.decrypt(reEncrypted)).contains("Bearer super-secret-token");
    }

    @Test
    void executesSavedTargetWithDecryptedHeadersAndQueryParameters() throws Exception {
        ApiTargetDto created = createTarget(
                "Echo", "GET", "/echo",
                Map.of("Authorization", "Bearer execution-token"));

        String response = mockMvc.perform(post("/api/apis/{id}/test", created.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.status").value(200))
                .andReturn().getResponse().getContentAsString();

        ApiTestResultDto result = objectMapper.readValue(response, ApiTestResultDto.class);
        assertThat(result.body()).contains("Bearer execution-token");
        assertThat(result.body()).contains("\"method\":\"GET\"");
        assertThat(result.body()).contains("page=2");
    }

    @Test
    void runsAdHocTestAndSurfacesUpstreamRateLimiting() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("method", "GET");
        payload.put("url", baseUrl + "/rate-limited");
        payload.put("headers", Map.of());
        payload.put("queryParams", Map.of());
        payload.put("body", null);

        String response = mockMvc.perform(post("/api/apis/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.upstreamRateLimited").value(true))
                .andReturn().getResponse().getContentAsString();

        ApiTestResultDto result = objectMapper.readValue(response, ApiTestResultDto.class);
        assertThat(result.ok()).isFalse();
        assertThat(result.error()).isNull();
    }

    @Test
    void followsRedirectsAndCountsHops() throws Exception {
        ApiTargetDto created = createTarget("Redirect", "GET", "/redirect", Map.of());

        String response = mockMvc.perform(post("/api/apis/{id}/test", created.id()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        ApiTestResultDto result = objectMapper.readValue(response, ApiTestResultDto.class);
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.redirectCount()).isEqualTo(1);
        assertThat(result.body()).contains("final");
    }

    @Test
    void rejectsUnsupportedSchemesAndMissingTargets() throws Exception {
        Map<String, Object> payload = payload("Bad", "GET", Map.of(), Map.of(), null);
        payload.put("url", "file:///etc/passwd");

        mockMvc.perform(post("/api/apis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").exists());

        mockMvc.perform(get("/api/apis/{id}", 999_999L))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/apis/{id}", 999_999L))
                .andExpect(status().isNotFound());
    }

    @Test
    void deletesTargets() throws Exception {
        ApiTargetDto created = createTarget("Temporary", "GET", "/echo", Map.of());

        mockMvc.perform(delete("/api/apis/{id}", created.id()))
                .andExpect(status().isNoContent());

        assertThat(repository.findAll()).isEmpty();
        mockMvc.perform(get("/api/apis")).andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(0));
    }

    private ApiTargetDto createTarget(
            String name, String method, String path, Map<String, String> headers) throws Exception {
        Map<String, Object> payload = payload(
                name, method, headers, Map.of("page", "2"), null);
        payload.put("url", baseUrl + path);
        MockHttpServletResponse response = mockMvc.perform(post("/api/apis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn().getResponse();
        return objectMapper.readValue(response.getContentAsString(), ApiTargetDto.class);
    }

    private static Map<String, Object> payload(
            String name, String method, Map<String, String> headers,
            Map<String, String> queryParams, String body) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("method", method);
        payload.put("url", baseUrl + "/echo");
        payload.put("headers", headers);
        payload.put("queryParams", queryParams);
        payload.put("body", body);
        return payload;
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
