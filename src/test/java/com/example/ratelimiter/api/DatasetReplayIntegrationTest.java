package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class DatasetReplayIntegrationTest {

    private static HttpServer server;
    private static String baseUrl;
    private static final AtomicInteger HITS = new AtomicInteger();
    private static volatile String lastQuery;
    private static volatile String lastHeader;
    private static volatile String lastBody;
    private static volatile String lastPath;

    @DynamicPropertySource
    static void replayProps(DynamicPropertyRegistry registry) {
        registry.add("gateway.replay.api-key", () -> "test-replay-key");
        registry.add("gateway.replay.dataset-api-key", () -> "test-dataset-key");
        registry.add("rate-limit.client-identity.api-keys.traffic-replay", () -> "test-replay-key");
        registry.add("rate-limit.client-identity.api-keys.dataset-replay", () -> "test-dataset-key");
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
            lastPath = exchange.getRequestURI().getPath();
            lastQuery = exchange.getRequestURI().getQuery();
            lastHeader = exchange.getRequestHeaders().getFirst("X-Request-Id");
            byte[] requestBytes = exchange.getRequestBody().readAllBytes();
            lastBody = new String(requestBytes, StandardCharsets.UTF_8);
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
        lastQuery = null;
        lastHeader = null;
        lastBody = null;
        lastPath = null;
    }

    @Test
    void validatesCsvAndReportsRowNumbers() throws Exception {
        ApiTargetDto target = createTarget(10, 60);
        String csv = "method,path,queryParams,headers,body,offsetMs\n"
                + "GET,/echo,a=1,x-request-id=abc,,\n"
                + "BOGUS,/echo,,,,\n"
                + "GET,http://evil.example,,,,0\n"
                + "POST,/echo,,,{\"ok\":true},0\n";
        MockMultipartFile file = new MockMultipartFile("file", "traffic.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8));

        String response = mockMvc.perform(multipart("/api/apis/{id}/runs/dataset/validate", target.id()).file(file))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var json = objectMapper.readTree(response);
        assertThat(json.get("valid").asBoolean()).isFalse();
        assertThat(json.get("fileType").asText()).isEqualTo("CSV");
        assertThat(json.get("errors")).hasSize(2);
        assertThat(json.get("errors").get(0).get("recordNumber").asInt()).isEqualTo(2);
        assertThat(json.get("errors").get(0).get("field").asText()).isEqualTo("method");
        assertThat(json.get("errors").get(1).get("recordNumber").asInt()).isEqualTo(3);
        assertThat(json.get("errors").get(1).get("field").asText()).isEqualTo("path");
        assertThat(HITS.get()).isZero();
    }

    @Test
    void rejectsInvalidHeadersAndMalformedJsonContent() throws Exception {
        ApiTargetDto target = createTarget(10, 60);
        MockMultipartFile wrongContent = new MockMultipartFile("file", "traffic.json", "application/json", "method,path".getBytes(StandardCharsets.UTF_8));
        String malformed = mockMvc.perform(multipart("/api/apis/{id}/runs/dataset/validate", target.id()).file(wrongContent))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(malformed).get("valid").asBoolean()).isFalse();

        String json = "[{\"method\":\"GET\",\"path\":\"/echo\",\"headers\":{\"authorization\":\"Bearer secret\"}}]";
        MockMultipartFile badHeader = new MockMultipartFile("file", "traffic.json", "application/json", json.getBytes(StandardCharsets.UTF_8));
        String response = mockMvc.perform(multipart("/api/apis/{id}/runs/dataset/validate", target.id()).file(badHeader))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(response).get("errors").get(0).get("field").asText()).isEqualTo("headers");
        assertThat(HITS.get()).isZero();
    }

    @Test
    void jsonDatasetReplaysEveryRecordThroughRealGatewayAndPersistsOutcomes() throws Exception {
        ApiTargetDto target = createTarget(2, 60);
        String json = "["
                + "{\"method\":\"POST\",\"path\":\"/echo\",\"queryParams\":{\"tenant\":\"a\"},\"headers\":{\"X-Request-Id\":\"dataset-1\"},\"body\":\"{\\\"n\\\":1}\",\"offsetMs\":0},"
                + "{\"method\":\"POST\",\"path\":\"/echo\",\"queryParams\":{\"tenant\":\"b\"},\"headers\":{\"X-Request-Id\":\"dataset-2\"},\"body\":\"{\\\"n\\\":2}\",\"offsetMs\":100},"
                + "{\"method\":\"GET\",\"path\":\"/echo\",\"queryParams\":{\"tenant\":\"c\"},\"headers\":{\"X-Request-Id\":\"dataset-3\"},\"body\":null,\"offsetMs\":200}"
                + "]";
        MockMultipartFile file = new MockMultipartFile("file", "traffic.json", "application/json", json.getBytes(StandardCharsets.UTF_8));

        TrafficRunDto run = startAndAwait(target.id(), file, 1);
        assertThat(run.status()).isEqualTo(TrafficRunStatus.COMPLETED);
        assertThat(run.source()).isEqualTo(TrafficSource.DATASET_REPLAY);
        assertThat(run.requestCount()).isEqualTo(3);
        assertThat(run.completedRequests()).isEqualTo(3);
        assertThat(run.allowedRequests()).isEqualTo(2);
        assertThat(run.rejectedRequests()).isEqualTo(1);
        assertThat(HITS.get()).isEqualTo(2);
        assertThat(run.samples()).hasSize(3);
        assertThat(run.samples()).allMatch(s -> s.source() == TrafficSource.DATASET_REPLAY);
        assertThat(run.samples().stream().filter(s -> s.outcome() == TrafficRunOutcome.UPSTREAM_SUCCESS).count()).isEqualTo(2);
        assertThat(run.samples().stream().filter(s -> s.outcome() == TrafficRunOutcome.GATEWAY_RATE_LIMITED).count()).isEqualTo(1);
        assertThat(sampleRepository.findByRunIdOrderBySampleIndexAsc(run.id())).hasSize(3);
    }

    @Test
    void csvDatasetForwardsSafeHeaderQueryAndBodyToUpstream() throws Exception {
        ApiTargetDto target = createTarget(10, 60, "");
        String csv = "method,path,queryParams,headers,body,offsetMs\n"
                + "POST,/echo,trace=7,x-request-id=csv-safe,{\"csv\":true},0\n";
        MockMultipartFile file = new MockMultipartFile("file", "traffic.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8));

        TrafficRunDto run = startAndAwait(target.id(), file, 1);
        assertThat(run.status()).isEqualTo(TrafficRunStatus.COMPLETED);
        assertThat(run.allowedRequests()).isEqualTo(1);
        assertThat(HITS.get()).isEqualTo(1);
        assertThat(lastPath).isEqualTo("/echo");
        assertThat(lastQuery).isEqualTo("tenant=ignored&trace=7");
        assertThat(lastHeader).isEqualTo("csv-safe");
        assertThat(lastBody).isEqualTo("{\"csv\":true}");
    }

    @Test
    void datasetStartRejectsUnregisteredTargetAndNeverReplaysPartialInvalidFile() throws Exception {
        ApiTargetDto target = createTarget(10, 60);
        String mixed = "method,path\nGET,/echo\nGET,http://evil.example\n";
        MockMultipartFile file = new MockMultipartFile("file", "traffic.csv", "text/csv", mixed.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/apis/{id}/runs/dataset", 999999L).file(file))
                .andExpect(status().isNotFound());
        mockMvc.perform(multipart("/api/apis/{id}/runs/dataset", target.id()).file(file))
                .andExpect(status().isBadRequest());
        assertThat(HITS.get()).isZero();
        assertThat(runRepository.count()).isZero();
    }

    private TrafficRunDto startAndAwait(Long targetId, MockMultipartFile file, int concurrency) throws Exception {
        String started = mockMvc.perform(multipart("/api/apis/{id}/runs/dataset", targetId)
                        .file(file)
                        .param("concurrency", String.valueOf(concurrency)))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String runId = objectMapper.readTree(started).get("id").asText();
        for (int attempt = 0; attempt < 160; attempt++) {
            String got = mockMvc.perform(get("/api/apis/runs/{runId}", runId)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            TrafficRunDto run = objectMapper.readValue(got, TrafficRunDto.class);
            if (run.status() != TrafficRunStatus.RUNNING) return run;
            Thread.sleep(50);
        }
        throw new AssertionError("Dataset replay did not complete in time");
    }

    private ApiTargetDto createTarget(int maxRequests, int windowSeconds) throws Exception {
        return createTarget(maxRequests, windowSeconds, "/echo");
    }

    private ApiTargetDto createTarget(int maxRequests, int windowSeconds, String targetPath) throws Exception {
        Map<String, Object> limit = new LinkedHashMap<>();
        limit.put("algorithm", "FIXED_WINDOW");
        limit.put("maxRequests", maxRequests);
        limit.put("windowSeconds", windowSeconds);
        limit.put("burstCapacity", maxRequests);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "Dataset replay target");
        payload.put("method", "POST");
        payload.put("url", baseUrl + targetPath);
        payload.put("headers", Map.of());
        payload.put("queryParams", Map.of("tenant", "ignored"));
        payload.put("body", null);
        payload.put("limit", limit);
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
