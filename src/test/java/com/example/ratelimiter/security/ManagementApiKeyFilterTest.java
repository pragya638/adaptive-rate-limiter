package com.example.ratelimiter.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;

class ManagementApiKeyFilterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void rejectsManagementRequestsWithoutTheConfiguredKey() throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, "expected"), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/apis");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("management API key");
    }

    @Test
    void allowsManagementRequestsWithTheConfiguredKey() throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, "expected"), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/apis");
        request.addHeader("X-Management-Key", "expected");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void rejectsPaddedManagementKey() throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, "expected"), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/apis");
        request.addHeader("X-Management-Key", " expected ");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void ignoresPublicRoutes() throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, "expected"), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isTrue();
    }

    @Test
    void requiresKeyForDetailedGatewayTelemetryRoutes() throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, "expected"), objectMapper);

        for (String path : List.of("/api/gateway/telemetry/detailed", "/api/gateway/requests/detailed")) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicBoolean invoked = new AtomicBoolean();

            filter.doFilter(request, response, chain(invoked));

            assertThat(invoked).isFalse();
            assertThat(response.getStatus()).isEqualTo(401);
        }
    }

    @Test
    void failsClosedWhenEnabledWithoutAKey() throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, ""), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/apis");
        request.addHeader("X-Management-Key", "anything");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void canBeDisabled() throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(false, ""), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/apis");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/%61pis",
            "/api/%61pis/1",
            "/api/gateway/telemetry/%64etailed",
            "/api/gateway/requests/%64etailed",
            "/api/gateway/%74elemetry/detailed",
            "/api/gateway/%72equests/detailed",
            "/api/gateway/telemetry/%64etailed;foo",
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
    void rejectsSuspiciousManagementPathsBeforeTheChainEvenWithAValidKey(String path) throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, "expected"), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.addHeader("X-Management-Key", "expected");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).doesNotContain("management API key");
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
    void requiresKeyForCanonicalManagementPaths(String path) throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, "expected"), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/apis",
            "/api/apis/1",
            "/api/gateway/telemetry/detailed",
            "/api/gateway/requests/detailed"
    })
    void allowsCanonicalManagementPathsWithAValidKey(String path) throws Exception {
        ManagementApiKeyFilter filter = new ManagementApiKeyFilter(properties(true, "expected"), objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.addHeader("X-Management-Key", "expected");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, chain(invoked));

        assertThat(invoked).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    private static FilterChain chain(AtomicBoolean invoked) {
        return (request, response) -> invoked.set(true);
    }

    private static ManagementSecurityProperties properties(boolean enabled, String apiKey) {
        ManagementSecurityProperties properties = new ManagementSecurityProperties();
        properties.setEnabled(enabled);
        properties.setApiKey(apiKey);
        return properties;
    }
}
