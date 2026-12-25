package com.example.ratelimiter.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.example.ratelimiter.api.ApiTargetService;
import com.example.ratelimiter.api.SsrfGuard;
import com.example.ratelimiter.api.TargetExecutionPlan;
import com.example.ratelimiter.api.TargetLimitAlgorithm;
import com.example.ratelimiter.api.TargetLimitConfig;
import com.example.ratelimiter.api.TargetMethod;
import com.example.ratelimiter.api.TargetRateLimiter;
import com.example.ratelimiter.config.ClientIdentityProperties;
import com.example.ratelimiter.config.RateLimitProperties;
import com.example.ratelimiter.gateway.adaptive.GatewayAdaptiveLimiter;
import com.example.ratelimiter.gateway.adaptive.GatewayAnomalySnapshot;
import com.example.ratelimiter.gateway.telemetry.GatewayTelemetry;
import com.example.ratelimiter.monitoring.TrafficMetrics;
import com.example.ratelimiter.ratelimit.RateLimitDecision;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;

class ApiGatewayDegradationTest {

    @Test
    void failClosedTargetQuotaDecisionReturnsServiceUnavailableAndNeverForwards() throws Exception {
        GatewayProperties gatewayProperties = new GatewayProperties();
        ApiTargetService targetService = mock(ApiTargetService.class);
        TargetRateLimiter targetRateLimiter = mock(TargetRateLimiter.class);
        GatewayAdaptiveLimiter adaptiveLimiter = mock(GatewayAdaptiveLimiter.class);
        GatewayForwarder forwarder = mock(GatewayForwarder.class);
        SsrfGuard ssrfGuard = mock(SsrfGuard.class);
        TrafficMetrics trafficMetrics = mock(TrafficMetrics.class);
        ClientIdentityProperties identityProperties = new ClientIdentityProperties();
        identityProperties.setEnabled(false);
        RateLimitProperties rateLimitProperties = new RateLimitProperties();
        rateLimitProperties.setStore(RateLimitProperties.StoreType.REDIS);
        ObjectMapper objectMapper = new ObjectMapper();
        GatewayReplayProperties replayProperties = new GatewayReplayProperties();
        GatewayTelemetry telemetry = mock(GatewayTelemetry.class);

        TargetLimitConfig config = new TargetLimitConfig(
                TargetLimitAlgorithm.FIXED_WINDOW, 2, 60, 2);
        when(targetService.executionPlan(77L)).thenReturn(new TargetExecutionPlan(
                77L, "Target", TargetMethod.GET, "http://127.0.0.1:9/echo",
                Map.of(), Map.of(), null, config));
        when(adaptiveLimiter.effectiveLimit(77L, 2)).thenReturn(2);
        when(adaptiveLimiter.anomalySnapshot(77L)).thenReturn(GatewayAnomalySnapshot.unavailable());
        when(targetRateLimiter.tryAcquire(eq(77L), eq("client"), any(TargetLimitConfig.class), anyInt()))
                .thenReturn(new RateLimitDecision(false, 2, 0, 7, true, true, 7));

        ApiGatewayFilter filter = new ApiGatewayFilter(
                gatewayProperties, targetService, targetRateLimiter, adaptiveLimiter, forwarder,
                ssrfGuard, trafficMetrics, identityProperties, rateLimitProperties, objectMapper,
                replayProperties, telemetry);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/gateway/77");
        request.addHeader("X-Client-Id", "client");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader(ApiGatewayFilter.HEADER_GATEWAY_ERROR))
                .isEqualTo("rate-limit-store-unavailable");
        assertThat(response.getHeader(ApiGatewayFilter.HEADER_STORE)).isEqualTo("REDIS");
        assertThat(response.getHeader(ApiGatewayFilter.HEADER_DEGRADED)).isEqualTo("true");
        assertThat(response.getHeader(ApiGatewayFilter.HEADER_DEGRADED_ACTION)).isEqualTo("FAIL_CLOSED");
        assertThat(response.getHeader(ApiGatewayFilter.HEADER_RETRY_AFTER)).isEqualTo("7");
        verifyNoInteractions(chain);
    }
}
