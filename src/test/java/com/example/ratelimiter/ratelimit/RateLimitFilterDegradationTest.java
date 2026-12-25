package com.example.ratelimiter.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.example.ratelimiter.config.RateLimitProperties;
import com.example.ratelimiter.monitoring.TrafficMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;

class RateLimitFilterDegradationTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-11-20T00:00:00Z"), ZoneOffset.UTC);

    private RateLimiter rateLimiter;
    private TrafficMetrics metrics;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        rateLimiter = mock(RateLimiter.class);
        metrics = new TrafficMetrics(CLOCK);
        filter = new RateLimitFilter(rateLimiter, new RateLimitProperties(), new ObjectMapper(), metrics);
    }

    @Test
    void allowedDegradedRequestExposesDegradationHeaders() throws Exception {
        when(rateLimiter.tryAcquire(anyString()))
                .thenReturn(new RateLimitDecision(true, 5, 4, 0, true, false));

        MockHttpServletResponse response = perform();

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader(RateLimitFilter.HEADER_DEGRADED)).isEqualTo("true");
        assertThat(response.getHeader(RateLimitFilter.HEADER_DEGRADED_ACTION)).isEqualTo("FAIL_OPEN");
        assertThat(response.getHeader(RateLimitFilter.HEADER_STORE)).isEqualTo("MEMORY");
    }

    @Test
    void failClosedRequestReturnsServiceUnavailableInsteadOfTooManyRequests() throws Exception {
        when(rateLimiter.tryAcquire(anyString()))
                .thenReturn(new RateLimitDecision(false, 5, 0, 30, true, true));

        MockHttpServletResponse response = perform();

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader(RateLimitFilter.HEADER_DEGRADED)).isEqualTo("true");
        assertThat(response.getHeader(RateLimitFilter.HEADER_DEGRADED_ACTION)).isEqualTo("FAIL_CLOSED");
        assertThat(response.getHeader("Retry-After")).isEqualTo("30");
        assertThat(response.getContentAsString()).contains("\"status\":503", "\"error\":\"Service Unavailable\"");
        assertThat(metrics.getOtherErrorResponses()).isEqualTo(1);
        assertThat(metrics.getRejectedByRateLimit()).isZero();
    }

    @Test
    void failOpenRejectionStillReturnsTooManyRequestsWithDegradationHeaders() throws Exception {
        when(rateLimiter.tryAcquire(anyString()))
                .thenReturn(new RateLimitDecision(false, 5, 0, 30, true, false));

        MockHttpServletResponse response = perform();

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader(RateLimitFilter.HEADER_DEGRADED)).isEqualTo("true");
        assertThat(response.getHeader(RateLimitFilter.HEADER_DEGRADED_ACTION)).isEqualTo("FAIL_OPEN");
        assertThat(metrics.getRejectedByRateLimit()).isEqualTo(1);
        assertThat(metrics.getOtherErrorResponses()).isZero();
    }

    private MockHttpServletResponse perform() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/demo");
        request.setRemoteAddr("127.0.0.1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
