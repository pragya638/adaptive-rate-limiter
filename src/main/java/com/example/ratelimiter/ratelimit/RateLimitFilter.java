package com.example.ratelimiter.ratelimit;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import com.example.ratelimiter.config.RateLimitProperties;
import com.example.ratelimiter.monitoring.TrafficMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * HTTP adapter for {@link RateLimiter}. All decision making lives in the
 * limiter; this filter only maps the result onto headers and a status code.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    public static final String HEADER_LIMIT = "X-RateLimit-Limit";
    public static final String HEADER_REMAINING = "X-RateLimit-Remaining";
    public static final String HEADER_STORE = "X-RateLimit-Store";
    public static final String HEADER_DEGRADED = "X-RateLimit-Store-Degraded";
    public static final String HEADER_DEGRADED_ACTION = "X-RateLimit-Store-Action";

    private final RateLimiter rateLimiter;
    private final RateLimitProperties properties;
    private final ObjectMapper objectMapper;
    private final TrafficMetrics trafficMetrics;
    private final ClientIdentityValidator identityValidator;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    public RateLimitFilter(RateLimiter rateLimiter, RateLimitProperties properties, ObjectMapper objectMapper,
            TrafficMetrics trafficMetrics) {
        this(rateLimiter, properties, objectMapper, trafficMetrics, null);
    }

    @Autowired
    public RateLimitFilter(RateLimiter rateLimiter, RateLimitProperties properties, ObjectMapper objectMapper,
            TrafficMetrics trafficMetrics, ClientIdentityValidator identityValidator) {
        this.rateLimiter = rateLimiter;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.trafficMetrics = trafficMetrics;
        this.identityValidator = identityValidator;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.isEnabled()) {
            return true;
        }
        String path = request.getRequestURI();
        if (matchesAny(properties.getExcludePaths(), path)) {
            return true;
        }
        return !matchesAny(properties.getIncludePaths(), path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        boolean isMetricsEndpoint = "/api/metrics".equals(request.getRequestURI())
                || pathMatcher.match("/api/metrics", request.getRequestURI());

        if (!isMetricsEndpoint) {
            trafficMetrics.recordRequest();
        }

        if (identityValidator != null && !identityValidator.isTrusted(request)) {
            if (!isMetricsEndpoint) {
                trafficMetrics.recordOtherError();
            }
            writeUnauthorized(request, response);
            return;
        }

        RateLimitDecision decision = rateLimiter.tryAcquire(resolveClientKey(request));

        response.setHeader(HEADER_LIMIT, Integer.toString(decision.limit()));
        response.setHeader(HEADER_REMAINING, Integer.toString(decision.remaining()));
        response.setHeader(HEADER_STORE, properties.getStore().name());
        response.setHeader(HEADER_DEGRADED, Boolean.toString(decision.degraded()));
        response.setHeader(HEADER_DEGRADED_ACTION, degradedAction(decision));

        if (!decision.allowed()) {
            if (!isMetricsEndpoint) {
                if (decision.degraded() && decision.failClosed()) {
                    trafficMetrics.recordOtherError();
                } else {
                    trafficMetrics.recordRejectedByRateLimit();
                }
            }
            if (decision.degraded() && decision.failClosed()) {
                writeStoreUnavailable(request, response, decision);
            } else {
                writeTooManyRequests(request, response, decision);
            }
            return;
        }
        if (!isMetricsEndpoint) {
            trafficMetrics.recordAllowed();
        }

        try {
            filterChain.doFilter(request, response);
        } catch (ServletException | IOException ex) {
            if (!isMetricsEndpoint && response.getStatus() < 400) {
                trafficMetrics.recordOtherError();
            }
            throw ex;
        } catch (RuntimeException ex) {
            if (!isMetricsEndpoint && response.getStatus() < 400) {
                trafficMetrics.recordOtherError();
            }
            throw ex;
        }

        if (!isMetricsEndpoint) {
            int status = response.getStatus();
            if (status >= 400 && status != HttpStatus.TOO_MANY_REQUESTS.value()) {
                trafficMetrics.recordOtherError();
            }
        }
    }

    private void writeUnauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.UNAUTHORIZED.value());
        body.put("error", HttpStatus.UNAUTHORIZED.getReasonPhrase());
        body.put("message", "Client id is not trusted. Provide a valid API key.");
        body.put("path", request.getRequestURI());
        objectMapper.writeValue(response.getOutputStream(), body);
    }

    private void writeTooManyRequests(HttpServletRequest request, HttpServletResponse response,
            RateLimitDecision decision) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.TOO_MANY_REQUESTS.value());
        body.put("error", HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase());
        body.put("message", "Rate limit exceeded. Try again in " + decision.retryAfterSeconds() + " second(s).");
        body.put("path", request.getRequestURI());
        objectMapper.writeValue(response.getOutputStream(), body);
    }

    private String degradedAction(RateLimitDecision decision) {
        if (!decision.degraded()) {
            return "NONE";
        }
        return decision.failClosed() ? "FAIL_CLOSED" : "FAIL_OPEN";
    }

    private void writeStoreUnavailable(HttpServletRequest request, HttpServletResponse response,
            RateLimitDecision decision) throws IOException {
        response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.SERVICE_UNAVAILABLE.value());
        body.put("error", HttpStatus.SERVICE_UNAVAILABLE.getReasonPhrase());
        body.put("message", "Rate-limit store is unavailable; request rejected by the configured failure mode.");
        body.put("path", request.getRequestURI());
        objectMapper.writeValue(response.getOutputStream(), body);
    }

    private String resolveClientKey(HttpServletRequest request) {
        String header = request.getHeader(properties.getClientIdHeader());
        return ClientKey.forStorage(ClientKey.resolve(header, request.getRemoteAddr()));
    }

    private boolean matchesAny(List<String> patterns, String path) {
        if (patterns == null || patterns.isEmpty()) {
            return false;
        }
        return patterns.stream().anyMatch(pattern -> pathMatcher.match(pattern, path));
    }
}
