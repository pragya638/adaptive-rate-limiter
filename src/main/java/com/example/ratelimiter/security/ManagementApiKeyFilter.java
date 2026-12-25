package com.example.ratelimiter.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriUtils;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Protects the control-plane routes that are intentionally excluded from the
 * public rate limiter. These routes can create, update, test and delete target
 * APIs, so they must not be exposed to anonymous callers in production.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@ConditionalOnProperty(name = "app.management.enabled", havingValue = "true")
public class ManagementApiKeyFilter extends OncePerRequestFilter {

    private static final List<String> PROTECTED_PATHS = List.of(
            "/api/apis",
            "/api/apis/**",
            "/api/tests",
            "/api/tests/**",
            "/api/gateway/telemetry/detailed",
            "/api/gateway/requests/detailed");
    private static final Pattern ENCODED_OCTET = Pattern.compile("%[0-9A-Fa-f]{2}");

    private final ManagementSecurityProperties properties;
    private final ObjectMapper objectMapper;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    public ManagementApiKeyFilter(ManagementSecurityProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.isEnabled()) {
            return true;
        }
        PathInspection inspection = inspect(request);
        if (inspection.invalid() || (inspection.suspicious() && inspection.withinApi())) {
            return false;
        }
        return !inspection.protectedPath();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        PathInspection inspection = inspect(request);
        if (inspection.invalid() || (inspection.suspicious() && inspection.withinApi())) {
            writeBadRequest(request, response);
            return;
        }
        String expected = properties.getApiKey();
        if (expected.isBlank() || !matches(expected, request.getHeader(properties.getApiKeyHeader()))) {
            writeUnauthorized(request, response);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private PathInspection inspect(HttpServletRequest request) {
        String rawPath = pathWithinApplication(request);
        String decodedPath;
        try {
            decodedPath = UriUtils.decode(rawPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return new PathInspection(true, true, false, isWithinApi(rawPath), rawPath);
        }
        boolean suspicious = !rawPath.equals(decodedPath)
                || rawPath.indexOf(';') >= 0
                || decodedPath.indexOf(';') >= 0
                || rawPath.contains("//")
                || rawPath.indexOf('\\') >= 0
                || decodedPath.indexOf('\\') >= 0
                || ENCODED_OCTET.matcher(decodedPath).find()
                || hasDotSegments(decodedPath);
        String canonicalPath = canonicalize(decodedPath);
        boolean protectedPath = isProtected(canonicalPath);
        boolean withinApi = isWithinApi(canonicalPath) || isWithinApi(decodedPath);
        return new PathInspection(false, suspicious, protectedPath, withinApi, canonicalPath);
    }

    private static String pathWithinApplication(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty()
                && (uri.equals(contextPath) || uri.startsWith(contextPath + "/"))) {
            uri = uri.substring(contextPath.length());
        }
        return uri.isEmpty() ? "/" : uri;
    }

    private boolean isProtected(String path) {
        return PROTECTED_PATHS.stream().anyMatch(pattern -> pathMatcher.match(pattern, path));
    }

    private static boolean isWithinApi(String path) {
        return path != null && (path.equals("/api") || path.startsWith("/api/"));
    }

    private static boolean hasDotSegments(String path) {
        for (String segment : path.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        return false;
    }

    private static String canonicalize(String decodedPath) {
        List<String> segments = new ArrayList<>();
        for (String segment : decodedPath.replace('\\', '/').split("/", -1)) {
            int matrixSeparator = segment.indexOf(';');
            if (matrixSeparator >= 0) {
                segment = segment.substring(0, matrixSeparator);
            }
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
                continue;
            }
            segments.add(segment);
        }
        return "/" + String.join("/", segments);
    }

    private static boolean matches(String expected, String provided) {
        if (provided == null || provided.isBlank()) {
            return false;
        }
        // Compare raw value (no trimming) to avoid accepting altered secrets.
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }

    private void writeUnauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        writeError(request, response, HttpStatus.UNAUTHORIZED, "A valid management API key is required.");
        response.setHeader("WWW-Authenticate", "ManagementKey");
    }

    private void writeBadRequest(HttpServletRequest request, HttpServletResponse response) throws IOException {
        writeError(request, response, HttpStatus.BAD_REQUEST, "Ambiguous request path.");
    }

    private void writeError(HttpServletRequest request, HttpServletResponse response, HttpStatus status, String message)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("Cache-Control", "no-store");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("error", status.getReasonPhrase());
        body.put("message", message);
        body.put("path", request.getRequestURI());
        objectMapper.writeValue(response.getOutputStream(), body);
    }

    private record PathInspection(
            boolean invalid,
            boolean suspicious,
            boolean protectedPath,
            boolean withinApi,
            String canonicalPath) {
    }
}
