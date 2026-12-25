package com.example.ratelimiter.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;

import com.example.ratelimiter.api.ApiTargetRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
        "app.management.enabled=true",
        "app.management.api-key=integration-management-key",
        "app.management.api-key-header=X-Management-Key",
        "rate-limit.enabled=false"
})
@AutoConfigureMockMvc
class ManagementApiKeyFilterIntegrationTest {

    private static final String MANAGEMENT_KEY_HEADER = "X-Management-Key";
    private static final String MANAGEMENT_KEY = "integration-management-key";
    private static final String MARKER = "SENSITIVE-MANAGEMENT-MARKER";
    private static final String TARGET_URL = "http://127.0.0.1:9/management-marker";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ApiTargetRepository repository;

    private long markerTargetId;

    @BeforeEach
    void createMarkerTarget() throws Exception {
        repository.deleteAll();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", MARKER + "-" + UUID.randomUUID());
        payload.put("method", "GET");
        payload.put("url", TARGET_URL);
        payload.put("headers", Map.of());
        payload.put("queryParams", Map.of());
        payload.put("body", null);
        payload.put("limit", Map.of(
                "algorithm", "FIXED_WINDOW",
                "maxRequests", 5,
                "windowSeconds", 30));

        String response = mockMvc.perform(post("/api/apis")
                        .header(MANAGEMENT_KEY_HEADER, MANAGEMENT_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        markerTargetId = objectMapper.readTree(response).get("id").asLong();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/%61pis",
            "/api/%61pis/1",
            "/api/gateway/telemetry/%64etailed",
            "/api/gateway/requests/%64etailed",
            "/api/gateway/%74elemetry/detailed",
            "/api/gateway/%72equests/detailed",
            "/api/gateway/telemetry/%64etailed;foo"
    })
    void confirmedBypassesAreRejectedWithoutAKey(String path) throws Exception {
        MvcResult result = mockMvc.perform(rawGet(path))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertNoManagementData(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/%61pis",
            "/api/%61pis/1",
            "/api/gateway/telemetry/%64etailed",
            "/api/gateway/requests/%64etailed",
            "/api/gateway/%74elemetry/detailed",
            "/api/gateway/%72equests/detailed",
            "/api/gateway/telemetry/%64etailed;foo"
    })
    void confirmedBypassesAreRejectedEvenWithAValidKey(String path) throws Exception {
        MvcResult result = mockMvc.perform(rawGet(path, MANAGEMENT_KEY_HEADER, MANAGEMENT_KEY))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertNoManagementData(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/%41pis",
            "/api/gateway/telemetry/%44etailed",
            "/api/gateway/%52equests/detailed",
            "/api/%2561pis",
            "/api/gateway/telemetry/%2564etailed",
            "/api/apis%2F1",
            "/api/apis%5C1",
            "/api/gateway/telemetry%2Fdetailed",
            "/api/gateway/telemetry%5Cdetailed",
            "/api/apis;foo",
            "/api/apis/1;foo",
            "/api/gateway/telemetry/detailed;foo",
            "//api/apis",
            "/api//apis",
            "/api/gateway//telemetry/detailed",
            "/api/apis/../apis",
            "/api/gateway/telemetry/../telemetry/detailed"
    })
    void suspiciousManagementPathVariantsAreRejectedBeforeControllerExecution(String path) throws Exception {
        MvcResult result = mockMvc.perform(rawGet(path, MANAGEMENT_KEY_HEADER, MANAGEMENT_KEY))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertNoManagementData(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/apis",
            "/api/apis/",
            "/api/apis/1",
            "/api/tests",
            "/api/tests/1",
            "/api/gateway/telemetry/detailed",
            "/api/gateway/telemetry/detailed/",
            "/api/gateway/requests/detailed",
            "/api/gateway/requests/detailed/"
    })
    void canonicalManagementPathsRequireAKey(String path) throws Exception {
        MvcResult result = mockMvc.perform(rawGet(path))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertNoManagementData(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/apis",
            "/api/gateway/telemetry/detailed",
            "/api/gateway/requests/detailed"
    })
    void canonicalManagementPathsWorkWithAValidKey(String path) throws Exception {
        mockMvc.perform(rawGet(path, MANAGEMENT_KEY_HEADER, MANAGEMENT_KEY))
                .andExpect(status().isOk());
    }

    @Test
    void canonicalTargetByIdWorksWithAValidKey() throws Exception {
        mockMvc.perform(rawGet("/api/apis/" + markerTargetId, MANAGEMENT_KEY_HEADER, MANAGEMENT_KEY))
                .andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/health",
            "/api/metrics",
            "/api/adaptive/status",
            "/api/system-status",
            "/api/history",
            "/api/gateway/telemetry",
            "/api/gateway/requests",
            "/api/gateway/status",
            "/api/gateway/adaptive",
            "/api/demo",
            "/livez",
            "/readyz"
    })
    void publicDashboardRoutesRemainAccessible(String path) throws Exception {
        MvcResult result = mockMvc.perform(rawGet(path))
                .andExpect(status().isOk())
                .andReturn();
        assertNoManagementData(result);
    }

    private void assertNoManagementData(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain(MARKER).doesNotContain(TARGET_URL);
    }

    private static RequestBuilder rawGet(String uri, String... headers) {
        return servletContext -> {
            MockHttpServletRequest request = new MockHttpServletRequest(servletContext, "GET", uri);
            request.setRequestURI(uri);
            request.setServletPath(uri);
            request.setPathInfo(null);
            request.setContextPath("");
            request.setQueryString(null);
            for (int i = 0; i < headers.length; i += 2) {
                request.addHeader(headers[i], headers[i + 1]);
            }
            return request;
        };
    }
}
