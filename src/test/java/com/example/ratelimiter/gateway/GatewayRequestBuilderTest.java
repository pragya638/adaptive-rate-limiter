package com.example.ratelimiter.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class GatewayRequestBuilderTest {

    @Test
    void filterResponseHeadersDropsHttp2PseudoHeadersAndGatewayOwnedHeaders() {
        Map<String, List<String>> upstream = new LinkedHashMap<>();
        upstream.put(":status", List.of("200"));
        upstream.put(":version", List.of("2"));
        upstream.put("content-type", List.of("application/json"));
        upstream.put("cache-control", List.of("no-cache"));
        upstream.put("X-Gateway-Error", List.of("spoofed"));
        upstream.put("X-Gateway-Target-Id", List.of("999"));

        Map<String, List<String>> filtered = GatewayRequestBuilder.filterResponseHeaders(upstream);

        assertThat(filtered).doesNotContainKey(":status");
        assertThat(filtered).doesNotContainKey(":version");
        assertThat(filtered).doesNotContainKey("X-Gateway-Error");
        assertThat(filtered).doesNotContainKey("X-Gateway-Target-Id");
        assertThat(filtered).containsEntry("content-type", List.of("application/json"));
        assertThat(filtered).containsEntry("cache-control", List.of("no-cache"));
    }

    @Test
    void filterResponseHeadersDropsUpstreamRateLimitHeadersAndRetryAfter() {
        Map<String, List<String>> upstream = new LinkedHashMap<>();
        upstream.put("x-ratelimit-limit", List.of("3600000"));
        upstream.put("X-RateLimit-Remaining", List.of("3599999"));
        upstream.put("x-ratelimit-reset", List.of("1790812826"));
        upstream.put("X-RateLimit-Upstream-Variant", List.of("variant"));
        upstream.put("Retry-After", List.of("7"));
        upstream.put("content-type", List.of("application/json"));

        Map<String, List<String>> filtered = GatewayRequestBuilder.filterResponseHeaders(upstream);

        assertThat(filtered).doesNotContainKey("x-ratelimit-limit");
        assertThat(filtered).doesNotContainKey("X-RateLimit-Remaining");
        assertThat(filtered).doesNotContainKey("x-ratelimit-reset");
        assertThat(filtered).doesNotContainKey("X-RateLimit-Upstream-Variant");
        assertThat(filtered).doesNotContainKey("Retry-After");
        assertThat(filtered).containsEntry("content-type", List.of("application/json"));
    }

    @Test
    void mergeRequestHeadersDropsCallerAcceptEncodingHeader() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/gateway/34");
        request.addHeader("accept-encoding", "gzip, deflate, br, zstd");
        request.addHeader("x-trace-id", "trace-1");

        Map<String, String> merged = GatewayRequestBuilder.mergeRequestHeaders(
                Map.of(), request, true, "X-Client-Id", "X-API-Key");

        assertThat(merged).doesNotContainKey("accept-encoding");
        assertThat(merged).containsEntry("x-trace-id", "trace-1");
    }
}
