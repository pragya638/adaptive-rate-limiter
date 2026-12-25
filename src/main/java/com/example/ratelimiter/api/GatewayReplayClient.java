package com.example.ratelimiter.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

@Component
public class GatewayReplayClient {

    private static final Set<String> BLOCKED_FORWARD_HEADERS = Set.of(
            "host", "connection", "content-length", "authorization", "cookie",
            "x-api-key", "x-client-id", "forwarded", "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-real-ip");

    private final HttpClient httpClient;
    private final String configuredBaseUrl;
    private final String clientId;
    private final String apiKey;
    private final String datasetClientId;
    private final String datasetApiKey;
    private final String clientIdHeader;
    private final String apiKeyHeader;
    private final Duration requestTimeout;
    private final Environment environment;

    public GatewayReplayClient(
            @Value("${gateway.replay.base-url:}") String configuredBaseUrl,
            @Value("${gateway.replay.client-id:traffic-replay}") String clientId,
            @Value("${gateway.replay.api-key:}") String apiKey,
            @Value("${gateway.replay.dataset-client-id:dataset-replay}") String datasetClientId,
            @Value("${gateway.replay.dataset-api-key:}") String datasetApiKey,
            @Value("${rate-limit.client-id-header:X-Client-Id}") String clientIdHeader,
            @Value("${rate-limit.client-identity.api-key-header:X-API-Key}") String apiKeyHeader,
            @Value("${app.outbound.connect-timeout:5s}") Duration connectTimeout,
            @Value("${app.outbound.request-timeout:15s}") Duration requestTimeout,
            Environment environment) {
        this.httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        this.configuredBaseUrl = configuredBaseUrl == null ? "" : configuredBaseUrl.trim();
        this.clientId = clientId;
        this.apiKey = apiKey;
        this.datasetClientId = datasetClientId == null || datasetClientId.isBlank() ? clientId : datasetClientId;
        this.datasetApiKey = datasetApiKey == null || datasetApiKey.isBlank() ? apiKey : datasetApiKey;
        this.clientIdHeader = clientIdHeader;
        this.apiKeyHeader = apiKeyHeader;
        this.requestTimeout = requestTimeout;
        this.environment = environment;
    }

    public ReplayGatewayResult send(Long targetId, TargetMethod method, String body) {
        return send(targetId, method, "", Map.of(), Map.of(), body);
    }

    public ReplayGatewayResult sendDataset(Long targetId, TargetMethod method, String pathSuffix,
            Map<String, String> queryParams, Map<String, String> headers, String body) {
        return sendWithIdentity(targetId, method, pathSuffix, queryParams, headers, body,
                datasetClientId, datasetApiKey, TrafficSource.DATASET_REPLAY);
    }

    public ReplayGatewayResult send(Long targetId, TargetMethod method, String pathSuffix,
            Map<String, String> queryParams, Map<String, String> headers, String body) {
        return sendWithIdentity(targetId, method, pathSuffix, queryParams, headers, body,
                clientId, apiKey, TrafficSource.PROFILE_SIMULATION);
    }

    private ReplayGatewayResult sendWithIdentity(Long targetId, TargetMethod method, String pathSuffix,
            Map<String, String> queryParams, Map<String, String> headers, String body,
            String identityClientId, String identityApiKey, TrafficSource fallbackSource) {
        long start = System.nanoTime();
        try {
            String uri = baseUrl() + "/gateway/" + targetId + normalizeSuffix(pathSuffix) + buildQuery(queryParams);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(uri)).timeout(requestTimeout);
            byte[] bytes = body == null ? new byte[0] : body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            boolean hasBody = bytes.length > 0 && method.sendsBody();
            if (hasBody) {
                b.method(method.name(), HttpRequest.BodyPublishers.ofByteArray(bytes));
            } else {
                b.method(method.name(), HttpRequest.BodyPublishers.noBody());
            }
            // Safe caller-supplied headers first (allowlist already enforced by validator); auth/source set last and win.
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    if (h.getKey() == null || h.getValue() == null) continue;
                    String lower = h.getKey().toLowerCase(Locale.ROOT).trim();
                    if (lower.isEmpty() || BLOCKED_FORWARD_HEADERS.contains(lower) || lower.startsWith("x-forwarded-")) continue;
                    if (lower.equalsIgnoreCase(clientIdHeader) || lower.equalsIgnoreCase(apiKeyHeader)) continue;
                    b.header(h.getKey(), h.getValue());
                }
            }
            if (hasBody && (headers == null || headers.keySet().stream().noneMatch(k -> "content-type".equalsIgnoreCase(k)))) {
                b.header("Content-Type", "application/json");
            }
            b.header(clientIdHeader, identityClientId);
            if (identityApiKey != null && !identityApiKey.isBlank()) {
                b.header(apiKeyHeader, identityApiKey);
            }
            HttpResponse<String> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            long latency = (System.nanoTime() - start) / 1_000_000L;
            String gatewayError = resp.headers().firstValue("X-Gateway-Error").orElse(null);
            String upstreamStatusHeader = resp.headers().firstValue("X-Gateway-Upstream-Status").orElse(null);
            String sourceHeader = resp.headers().firstValue("X-Gateway-Traffic-Source").orElse(null);
            Integer upstreamStatus = upstreamStatusHeader == null ? null : parseInt(upstreamStatusHeader);
            TrafficSource source = parseSource(sourceHeader);
            return classify(resp.statusCode(), gatewayError, upstreamStatus, latency, null, source);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            long latency = (System.nanoTime() - start) / 1_000_000L;
            return new ReplayGatewayResult(false, 0, latency, false, false, false, TrafficRunOutcome.CONNECTION_FAILURE, "Interrupted", null, fallbackSource);
        } catch (Exception ex) {
            long latency = (System.nanoTime() - start) / 1_000_000L;
            boolean timeout = ex instanceof java.net.http.HttpTimeoutException;
            return new ReplayGatewayResult(false, 0, latency, false, false, timeout,
                    timeout ? TrafficRunOutcome.UPSTREAM_TIMEOUT : TrafficRunOutcome.CONNECTION_FAILURE,
                    sanitize(ex.getMessage()), null, fallbackSource);
        }
    }

    private static String normalizeSuffix(String suffix) {
        if (suffix == null || suffix.isBlank() || "/".equals(suffix)) return "";
        String s = suffix.trim();
        if (!s.startsWith("/")) s = "/" + s;
        return s;
    }

    private static String buildQuery(Map<String, String> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("?");
        boolean first = true;
        for (Map.Entry<String, String> e : queryParams.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null) continue;
            if (!first) sb.append('&');
            sb.append(UriUtils.encodeQueryParam(e.getKey(), java.nio.charset.StandardCharsets.UTF_8));
            sb.append('=');
            sb.append(UriUtils.encodeQueryParam(e.getValue(), java.nio.charset.StandardCharsets.UTF_8));
            first = false;
        }
        return first ? "" : sb.toString();
    }

    private String baseUrl() {
        if (!configuredBaseUrl.isBlank()) {
            return configuredBaseUrl.endsWith("/") ? configuredBaseUrl.substring(0, configuredBaseUrl.length() - 1) : configuredBaseUrl;
        }
        String port = environment.getProperty("local.server.port", environment.getProperty("server.port", "8080"));
        return "http://127.0.0.1:" + port;
    }

    static ReplayGatewayResult classify(int status, String gatewayError, Integer upstreamStatus, long latencyMs, String error, TrafficSource source) {
        boolean gatewayLimited = status == 429 && "gateway-rate-limited".equals(gatewayError);
        // Upstream responded if gateway forwarded and relayed it (header present).
        boolean upstreamResponded = upstreamStatus != null;
        boolean authFailed = !upstreamResponded && status == 401;
        if (gatewayLimited) {
            return new ReplayGatewayResult(false, 429, latencyMs, true, false, false, TrafficRunOutcome.GATEWAY_RATE_LIMITED, null, 429, source);
        }
        if (authFailed) {
            return new ReplayGatewayResult(false, 401, latencyMs, false, false, false, TrafficRunOutcome.AUTHENTICATION_FAILED, "Gateway authentication failed", null, source);
        }
        if (!upstreamResponded) {
            // Gateway-side failure (bad request, blocked target, upstream unreachable, etc.)
            return new ReplayGatewayResult(false, status, latencyMs, false, false, false, TrafficRunOutcome.CONNECTION_FAILURE, gatewayError, null, source);
        }
        int effective = upstreamStatus;
        boolean upstreamLimited = "upstream-rate-limited".equals(gatewayError) || effective == 429;
        if (upstreamLimited) {
            return new ReplayGatewayResult(true, effective, latencyMs, false, true, false, TrafficRunOutcome.UPSTREAM_RATE_LIMITED, null, effective, source);
        }
        if (effective >= 500) {
            return new ReplayGatewayResult(true, effective, latencyMs, false, false, false, TrafficRunOutcome.UPSTREAM_SERVER_ERROR, null, effective, source);
        }
        if (effective >= 400) {
            return new ReplayGatewayResult(true, effective, latencyMs, false, false, false, TrafficRunOutcome.UPSTREAM_CLIENT_ERROR, null, effective, source);
        }
        if (effective >= 200) {
            return new ReplayGatewayResult(true, effective, latencyMs, false, false, false, TrafficRunOutcome.UPSTREAM_SUCCESS, null, effective, source);
        }
        return new ReplayGatewayResult(true, effective, latencyMs, false, false, false, TrafficRunOutcome.UPSTREAM_CLIENT_ERROR, null, effective, source);
    }

    private static TrafficSource parseSource(String v) {
        if (v == null || v.isBlank()) return TrafficSource.PROFILE_SIMULATION;
        try { return TrafficSource.valueOf(v.trim()); } catch (RuntimeException e) { return TrafficSource.PROFILE_SIMULATION; }
    }

    private static Integer parseInt(String v) {
        try { return Integer.parseInt(v); } catch (Exception e) { return null; }
    }

    private static String sanitize(String msg) {
        if (msg == null) return null;
        String s = msg.replaceAll("(?i)(x-api-key|authorization|cookie)\\s*[:=]\\s*[^,;\\s]+", "$1=[redacted]");
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    public record ReplayGatewayResult(
            boolean allowedByGateway,
            int status,
            long latencyMs,
            boolean gatewayRateLimited,
            boolean upstreamRateLimited,
            boolean timeout,
            TrafficRunOutcome outcome,
            String error,
            Integer upstreamStatus,
            TrafficSource source) { }
}
