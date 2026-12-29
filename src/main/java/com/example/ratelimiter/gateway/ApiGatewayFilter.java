package com.example.ratelimiter.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import com.example.ratelimiter.api.ApiTargetService;
import com.example.ratelimiter.api.InvalidTargetException;
import com.example.ratelimiter.api.SsrfGuard;
import com.example.ratelimiter.api.TargetExecutionPlan;
import com.example.ratelimiter.api.TargetMethod;
import com.example.ratelimiter.api.TargetRateLimiter;
import com.example.ratelimiter.config.ClientIdentityProperties;
import com.example.ratelimiter.config.RateLimitProperties;
import com.example.ratelimiter.gateway.adaptive.GatewayAdaptiveLimiter;
import com.example.ratelimiter.gateway.adaptive.GatewayAnomalySnapshot;
import com.example.ratelimiter.gateway.telemetry.GatewayDecision;
import com.example.ratelimiter.gateway.telemetry.GatewayTelemetry;
import com.example.ratelimiter.monitoring.TrafficMetrics;
import com.example.ratelimiter.ratelimit.ClientKey;
import com.example.ratelimiter.ratelimit.RateLimitDecision;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.ratelimiter.api.TrafficSource;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Public inbound API gateway.
 *
 * <p>Requests to {@code /gateway/{targetId}/**} are authenticated, checked
 * against the target's configured limit, forwarded to the registered upstream,
 * and the upstream response is relayed back unchanged (minus hop-by-hop
 * headers). Rejected requests never reach the upstream.
 *
 * <p>The gateway is intentionally implemented as a servlet filter rather than a
 * Spring MVC controller so arbitrary methods (including PATCH) and raw bodies
 * can be handled uniformly.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class ApiGatewayFilter extends OncePerRequestFilter {

    public static final String PREFIX = "/gateway/";
    public static final String HEADER_LIMIT = "X-RateLimit-Limit";
    public static final String HEADER_REMAINING = "X-RateLimit-Remaining";
    public static final String HEADER_RESET = "X-RateLimit-Reset";
    public static final String HEADER_ALGORITHM = "X-RateLimit-Algorithm";
    public static final String HEADER_RETRY_AFTER = HttpHeaders.RETRY_AFTER;
    public static final String HEADER_GATEWAY_ERROR = "X-Gateway-Error";
    public static final String HEADER_UPSTREAM_STATUS = "X-Gateway-Upstream-Status";
    public static final String HEADER_TARGET_ID = "X-Gateway-Target-Id";
    public static final String HEADER_LATENCY = "X-Gateway-Latency-Ms";
    public static final String HEADER_STORE = "X-RateLimit-Store";
    public static final String HEADER_DEGRADED = "X-RateLimit-Store-Degraded";
    public static final String HEADER_DEGRADED_ACTION = "X-RateLimit-Store-Action";

    private static final Logger log = LoggerFactory.getLogger(ApiGatewayFilter.class);
    private static final Set<String> ALLOWED_METHODS = Set.of(
            "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private static final Set<String> FORWARDED_METHODS = Set.of(
            "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD");

    private final GatewayProperties gatewayProperties;
    private final ApiTargetService targetService;
    private final TargetRateLimiter targetRateLimiter;
    private final GatewayAdaptiveLimiter gatewayAdaptiveLimiter;
    private final GatewayForwarder forwarder;
    private final SsrfGuard ssrfGuard;
    private final TrafficMetrics trafficMetrics;
    private final ClientIdentityProperties identityProperties;
    private final RateLimitProperties rateLimitProperties;
    private final ObjectMapper objectMapper;
    private final GatewayReplayProperties replayProperties;
    private final GatewayTelemetry gatewayTelemetry;

    public ApiGatewayFilter(GatewayProperties gatewayProperties,
            ApiTargetService targetService,
            TargetRateLimiter targetRateLimiter,
            GatewayAdaptiveLimiter gatewayAdaptiveLimiter,
            GatewayForwarder forwarder,
            SsrfGuard ssrfGuard,
            TrafficMetrics trafficMetrics,
            ClientIdentityProperties identityProperties,
            RateLimitProperties rateLimitProperties,
            ObjectMapper objectMapper,
            GatewayReplayProperties replayProperties,
            GatewayTelemetry gatewayTelemetry) {
        this.gatewayProperties = gatewayProperties;
        this.targetService = targetService;
        this.targetRateLimiter = targetRateLimiter;
        this.gatewayAdaptiveLimiter = gatewayAdaptiveLimiter;
        this.forwarder = forwarder;
        this.ssrfGuard = ssrfGuard;
        this.trafficMetrics = trafficMetrics;
        this.identityProperties = identityProperties;
        this.rateLimitProperties = rateLimitProperties;
        this.objectMapper = objectMapper;
        this.replayProperties = replayProperties;
        this.gatewayTelemetry = gatewayTelemetry;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !gatewayProperties.isEnabled()
                || !request.getRequestURI().startsWith(PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        long telemetryStartNanos = System.nanoTime();
        try {
        String path = request.getRequestURI();
        String method = request.getMethod().toUpperCase(Locale.ROOT);

        if (!ALLOWED_METHODS.contains(method)) {
            response.setHeader(HttpHeaders.ALLOW, String.join(", ", ALLOWED_METHODS));
            writeError(request, response, HttpStatus.METHOD_NOT_ALLOWED,
                    "Unsupported HTTP method: " + method);
            return;
        }

        TargetPath targetPath;
        try {
            targetPath = parsePath(path);
        } catch (IllegalArgumentException ex) {
            writeError(request, response, HttpStatus.BAD_REQUEST, ex.getMessage());
            return;
        }

        String clientId = authenticate(request);
        if (clientId == null) {
            response.setHeader("WWW-Authenticate", "ApiKey");
            writeError(request, response, HttpStatus.UNAUTHORIZED,
                    "A valid X-Client-Id and X-API-Key pair is required.");
            return;
        }
        trafficMetrics.recordRequest();
        TrafficSource trafficSource = resolveSource(clientId);
        String applicationName = resolveApplicationName(clientId, trafficSource);
        // Trusted server-side metadata (upstream headers are stripped before relay).
        response.setHeader("X-Gateway-Traffic-Source", trafficSource.name());
        response.setHeader("X-Gateway-Application-Name", applicationName);

        TargetExecutionPlan plan;
        try {
            plan = targetService.executionPlan(targetPath.targetId());
        } catch (ResponseStatusException ex) {
            trafficMetrics.recordOtherError();
            HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
            writeError(request, response,
                    status == null ? HttpStatus.NOT_FOUND : status,
                    ex.getReason() == null ? "Target API was not found." : ex.getReason());
            return;
        }

        request.setAttribute("gateway.targetName", plan.targetName());
        response.setHeader(HEADER_TARGET_ID, String.valueOf(plan.targetId()));

        if ("OPTIONS".equals(method)) {
            response.setHeader(HttpHeaders.ALLOW, String.join(", ", FORWARDED_METHODS));
            response.setStatus(HttpStatus.NO_CONTENT.value());
            trafficMetrics.recordAllowed();
            return;
        }

        gatewayAdaptiveLimiter.recordRequest(plan.targetId(), plan.limit().maxRequests());
        int effectiveLimit = gatewayAdaptiveLimiter.effectiveLimit(
                plan.targetId(), plan.limit().maxRequests());
        RateLimitDecision decision = targetRateLimiter.tryAcquire(
                plan.targetId(), clientId, plan.limit(), effectiveLimit);
        request.setAttribute("gateway.effectiveLimit", decision.limit());
        request.setAttribute("gateway.remainingQuota", decision.remaining());
        writeRateLimitHeaders(response, decision, plan.limit().windowSeconds());
        response.setHeader(HEADER_ALGORITHM, plan.limit().algorithm().name());

        if (!decision.allowed()) {
            if (decision.degraded() && decision.failClosed()) {
                trafficMetrics.recordOtherError();
                response.setHeader(HEADER_GATEWAY_ERROR, "rate-limit-store-unavailable");
                writeError(request, response, HttpStatus.SERVICE_UNAVAILABLE,
                        "Rate-limit store is unavailable; request rejected by the configured failure mode.");
                return;
            }
            gatewayAdaptiveLimiter.recordRejection(plan.targetId());
            trafficMetrics.recordRejectedByRateLimit();
            response.setHeader(HEADER_GATEWAY_ERROR, "gateway-rate-limited");
            writeError(request, response, HttpStatus.TOO_MANY_REQUESTS,
                    "Gateway rate limit exceeded. Try again in "
                            + decision.retryAfterSeconds() + " second(s).");
            return;
        }

        trafficMetrics.recordAllowed();

        URI upstream;
        try {
            upstream = GatewayRequestBuilder.buildTargetUri(
                    plan.url(),
                    targetPath.suffix(),
                    request.getQueryString(),
                    plan.queryParams(),
                    rateLimitProperties.getClientIdHeader(),
                    identityProperties.getApiKeyHeader());
            ssrfGuard.validate(upstream.toString());
        } catch (GatewayRequestBuilder.InvalidGatewayRequestException ex) {
            trafficMetrics.recordOtherError();
            writeError(request, response, HttpStatus.BAD_REQUEST, ex.getMessage());
            return;
        } catch (InvalidTargetException ex) {
            trafficMetrics.recordOtherError();
            response.setHeader(HEADER_GATEWAY_ERROR, "blocked-target");
            writeError(request, response, HttpStatus.BAD_GATEWAY,
                    "The configured upstream target is not allowed: " + ex.getMessage());
            return;
        } catch (IllegalArgumentException ex) {
            trafficMetrics.recordOtherError();
            writeError(request, response, HttpStatus.BAD_REQUEST, "The request URL is not valid.");
            return;
        }

        byte[] body;
        try {
            body = readBody(request.getInputStream(), gatewayProperties.getMaxRequestBodyBytes());
        } catch (RequestBodyTooLargeException ex) {
            trafficMetrics.recordOtherError();
            writeError(request, response, HttpStatus.PAYLOAD_TOO_LARGE, ex.getMessage());
            return;
        }

        Map<String, String> headers = GatewayRequestBuilder.mergeRequestHeaders(
                plan.headers(), request, gatewayProperties.isForwardClientHeaders(),
                rateLimitProperties.getClientIdHeader(), identityProperties.getApiKeyHeader());

        TargetMethod targetMethod = TargetMethod.parse(method);
        GatewayResponse upstreamResponse = forwarder.forward(targetMethod, upstream, headers, body);
        gatewayAdaptiveLimiter.recordOutcome(plan.targetId(),
                upstreamResponse.error() != null || upstreamResponse.status() >= 500);

        relay(request, response, upstreamResponse);
        } finally {
            recordTelemetry(request, response, telemetryStartNanos);
        }
    }

    /**
     * Persists a telemetry row for every authenticated gateway request. Fields
     * are read back from the response headers the filter already set, so the
     * recorded data reflects exactly what the client received.
     */
    private void recordTelemetry(HttpServletRequest request, HttpServletResponse response, long startNanos) {
        String source = response.getHeader("X-Gateway-Traffic-Source");
        String targetHeader = response.getHeader(HEADER_TARGET_ID);
        if (source == null && targetHeader == null) {
            return;
        }
        Long targetId = null;
        if (targetHeader != null && !targetHeader.isBlank()) {
            try {
                targetId = Long.parseLong(targetHeader.trim());
            } catch (NumberFormatException ignored) {
                targetId = null;
            }
        }
        String clientId = ClientKey.sanitize(request.getHeader(rateLimitProperties.getClientIdHeader()));
        String targetName = (String) request.getAttribute("gateway.targetName");
        String gatewayError = response.getHeader(HEADER_GATEWAY_ERROR);
        int status = response.getStatus();

        GatewayDecision decision;
        if (status == HttpStatus.TOO_MANY_REQUESTS.value() || "gateway-rate-limited".equals(gatewayError)) {
            decision = GatewayDecision.REJECTED;
        } else if (status >= 500 || gatewayError != null) {
            decision = GatewayDecision.ERROR;
        } else {
            decision = GatewayDecision.ALLOWED;
        }

        long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;
        String latencyHeader = response.getHeader(HEADER_LATENCY);
        if (latencyHeader != null) {
            try {
                latencyMs = Long.parseLong(latencyHeader.trim());
            } catch (NumberFormatException ignored) {
                // keep measured latency
            }
        }

        GatewayAnomalySnapshot anomaly = targetId == null
                ? GatewayAnomalySnapshot.unavailable()
                : gatewayAdaptiveLimiter.anomalySnapshot(targetId);

        Integer effectiveLimit = firstNonNull(
                toInteger(request.getAttribute("gateway.effectiveLimit")),
                parseIntegerHeader(response.getHeader(HEADER_LIMIT)));
        Integer remainingQuota = firstNonNull(
                toInteger(request.getAttribute("gateway.remainingQuota")),
                parseIntegerHeader(response.getHeader(HEADER_REMAINING)));

        String applicationName = response.getHeader("X-Gateway-Application-Name");
        gatewayTelemetry.record(
                clientId,
                applicationName == null ? "Unregistered Client" : applicationName,
                source == null ? TrafficSource.LIVE_EXTERNAL_CLIENT.name() : source,
                targetId,
                targetName,
                request.getMethod(),
                request.getRequestURI(),
                status,
                latencyMs,
                decision,
                anomaly,
                gatewayError,
                effectiveLimit,
                remainingQuota);
    }

    private void relay(HttpServletRequest request, HttpServletResponse response,
            GatewayResponse upstreamResponse) throws IOException {
        response.setHeader(HEADER_LATENCY, Long.toString(upstreamResponse.latencyMs()));

        if (upstreamResponse.error() != null) {
            log.debug("Gateway upstream failure for {}: {}", request.getRequestURI(), upstreamResponse.error());
            trafficMetrics.recordOtherError();
            response.setHeader(HEADER_GATEWAY_ERROR, "upstream-unreachable");
            writeError(request, response, HttpStatus.BAD_GATEWAY,
                    "The upstream target could not be reached.");
            return;
        }

        response.setStatus(upstreamResponse.status());
        response.setHeader(HEADER_UPSTREAM_STATUS, Integer.toString(upstreamResponse.status()));

        // Upstream headers are filtered (x-gateway-* stripped) before relay; trusted gateway metadata is set explicitly.
        for (Map.Entry<String, List<String>> header
                : GatewayRequestBuilder.filterResponseHeaders(upstreamResponse.headers()).entrySet()) {
            for (String value : header.getValue()) {
                response.addHeader(header.getKey(), value);
            }
        }
        // trusted gateway metadata wins over any upstream value (defense-in-depth; filter already strips x-gateway-*)
        response.setHeader("X-Gateway-Target-Id", response.getHeader("X-Gateway-Target-Id")); // keep existing
        response.setHeader(HEADER_UPSTREAM_STATUS, Integer.toString(upstreamResponse.status()));
        response.setHeader(HEADER_LATENCY, Long.toString(upstreamResponse.latencyMs()));
        if (upstreamResponse.upstreamRateLimited()) {
            response.setHeader(HEADER_GATEWAY_ERROR, "upstream-rate-limited");
        } else if (upstreamResponse.status() >= 500) {
            trafficMetrics.recordOtherError();
        }

        if (!"HEAD".equalsIgnoreCase(request.getMethod()) && upstreamResponse.body().length > 0) {
            response.setContentLength(upstreamResponse.body().length);
            try (OutputStream output = response.getOutputStream()) {
                output.write(upstreamResponse.body());
                output.flush();
            }
        }
    }

    /**
     * Returns the trusted client id or {@code null} when authentication fails.
     */
    private String authenticate(HttpServletRequest request) {
        String header = request.getHeader(rateLimitProperties.getClientIdHeader());
        String clientId = ClientKey.sanitize(header);
        if (clientId == null) {
            return null;
        }
        if (!identityProperties.isEnabled()) {
            return clientId;
        }
        if (identityProperties.getHeaderOnlyClients().contains(clientId)) {
            return clientId;
        }
        if (!gatewayProperties.isRequireClientApiKey()) {
            return clientId;
        }
        String expected = identityProperties.getApiKeys().get(clientId);
        if (expected == null || expected.isBlank()) {
            return null;
        }
        String provided = request.getHeader(identityProperties.getApiKeyHeader());
        if (provided == null || provided.isBlank()) {
            return null;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8)) ? clientId : null;
    }

    private TargetPath parsePath(String path) {
        String rest = path.substring(PREFIX.length());
        int slash = rest.indexOf('/');
        String idPart = slash < 0 ? rest : rest.substring(0, slash);
        String suffix = slash < 0 ? "" : rest.substring(slash);
        if (idPart.isBlank()) {
            throw new IllegalArgumentException("A target id is required in the gateway path.");
        }
        long targetId;
        try {
            targetId = Long.parseLong(idPart);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("The gateway target id must be numeric.");
        }
        if (targetId < 1) {
            throw new IllegalArgumentException("The gateway target id must be positive.");
        }
        return new TargetPath(targetId, suffix);
    }

    private void writeRateLimitHeaders(HttpServletResponse response, RateLimitDecision decision,
            int windowSeconds) {
        response.setHeader(HEADER_LIMIT, Integer.toString(decision.limit()));
        response.setHeader(HEADER_REMAINING, Integer.toString(decision.remaining()));
        response.setHeader(HEADER_STORE, rateLimitProperties.getStore().name());
        response.setHeader(HEADER_DEGRADED, Boolean.toString(decision.degraded()));
        response.setHeader(HEADER_DEGRADED_ACTION, degradedAction(decision));
        long secondsUntilReset = decision.resetAfterSeconds() > 0
                ? decision.resetAfterSeconds()
                : Math.max(1, (long) windowSeconds);
        response.setHeader(HEADER_RESET, Long.toString(Instant.now().getEpochSecond() + secondsUntilReset));
        if (!decision.allowed()) {
            response.setHeader(HEADER_RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));
        }
    }

    private String degradedAction(RateLimitDecision decision) {
        if (!decision.degraded()) {
            return "NONE";
        }
        return decision.failClosed() ? "FAIL_CLOSED" : "FAIL_OPEN";
    }

    private void writeError(HttpServletRequest request, HttpServletResponse response,
            HttpStatus status, String message) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("error", status.getReasonPhrase());
        body.put("message", message);
        body.put("path", request.getRequestURI());
        objectMapper.writeValue(response.getOutputStream(), body);
    }

    private static byte[] readBody(InputStream input, int maxBytes) throws IOException {
        byte[] bytes = input.readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw new RequestBodyTooLargeException(
                    "Request body exceeds the gateway limit of " + maxBytes + " bytes.");
        }
        return bytes;
    }

    private TrafficSource resolveSource(String clientId) {
        if (replayProperties == null || replayProperties.getClientSources() == null) {
            return TrafficSource.LIVE_EXTERNAL_CLIENT;
        }
        String mapped = replayProperties.getClientSources().get(clientId);
        if (mapped == null || mapped.isBlank()) {
            return TrafficSource.LIVE_EXTERNAL_CLIENT;
        }
        try {
            TrafficSource source = TrafficSource.valueOf(mapped.trim());
            if (source == TrafficSource.LIVE_EXTERNAL_CLIENT && isLocallyTrustedClient(clientId)) {
                return TrafficSource.DEMO_CLIENT;
            }
            return source;
        } catch (RuntimeException ex) {
            return TrafficSource.LIVE_EXTERNAL_CLIENT;
        }
    }

    private String resolveApplicationName(String clientId, TrafficSource source) {
        if (replayProperties != null && replayProperties.getClientNames() != null) {
            String configured = replayProperties.getClientNames().get(clientId);
            if (configured != null && !configured.isBlank()) {
                return configured;
            }
        }
        return switch (source) {
            case DEMO_CLIENT -> humanizeClientId(clientId) + " (Demo)";
            case PROFILE_SIMULATION -> humanizeClientId(clientId) + " (Simulation)";
            case DATASET_REPLAY -> humanizeClientId(clientId) + " (Replay)";
            case LIVE_EXTERNAL_CLIENT -> humanizeClientId(clientId);
        };
    }

    private boolean isLocallyTrustedClient(String clientId) {
        if (identityProperties == null || identityProperties.getHeaderOnlyClients() == null) {
            return false;
        }
        return identityProperties.getHeaderOnlyClients().contains(clientId);
    }

    private static String humanizeClientId(String clientId) {
        if (clientId == null || clientId.isBlank()) {
            return "Unknown Client";
        }
        String[] parts = clientId.replace('_', '-').split("-");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) {
                out.append(part.substring(1));
            }
        }
        return out.length() == 0 ? "Unknown Client" : out.toString();
    }

    private record TargetPath(long targetId, String suffix) {
    }

    private static final class RequestBodyTooLargeException extends IOException {
        RequestBodyTooLargeException(String message) {
            super(message);
        }
    }


    private static Integer parseIntegerHeader(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Integer toInteger(Object value) {
        return value instanceof Integer integer ? integer : null;
    }

    private static Integer firstNonNull(Integer first, Integer second) {
        return first != null ? first : second;
    }
}
