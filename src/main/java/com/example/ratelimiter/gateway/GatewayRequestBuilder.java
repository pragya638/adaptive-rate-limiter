package com.example.ratelimiter.gateway;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.web.util.UriUtils;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Pure helpers used by the gateway filter to build safe upstream URLs and to
 * copy only safe headers in each direction. Kept static and side-effect free so
 * the logic can be unit tested without a servlet container.
 */
final class GatewayRequestBuilder {

    /** Request headers that must never be forwarded from the gateway caller. */
    private static final Set<String> BLOCKED_REQUEST_HEADERS = Set.of(
            "accept-encoding",
            "host",
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "content-length",
            "expect",
            "authorization",
            "cookie",
            "forwarded",
            "x-forwarded-for",
            "x-forwarded-host",
            "x-forwarded-proto",
            "x-real-ip");

    /** Response headers that must not be relayed back to the gateway caller. */
    private static final Set<String> BLOCKED_RESPONSE_HEADERS = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "content-length",
            "retry-after");

    /** Gateway-owned metadata headers; upstream must never be able to spoof these. */
    private static final Set<String> GATEWAY_OWNED_HEADERS = Set.of(
            "x-gateway-error",
            "x-gateway-upstream-status",
            "x-gateway-traffic-source",
            "x-gateway-target-id",
            "x-gateway-latency-ms");

    private GatewayRequestBuilder() {
    }

    static URI buildTargetUri(String baseUrl, String suffix, String incomingQuery,
            Map<String, String> configuredQueryParams, String clientIdHeader, String apiKeyHeader) {
        URI base = URI.create(baseUrl.trim());
        String basePath = base.getRawPath() == null ? "" : base.getRawPath();
        if (basePath.endsWith("/") && basePath.length() > 1) {
            basePath = basePath.substring(0, basePath.length() - 1);
        }

        String safeSuffix = validateSuffix(suffix);
        String combinedPath = basePath + safeSuffix;
        if (combinedPath.isEmpty()) {
            combinedPath = "/";
        }

        List<String> queryParts = new ArrayList<>();
        if (base.getRawQuery() != null && !base.getRawQuery().isBlank()) {
            queryParts.add(base.getRawQuery());
        }
        if (configuredQueryParams != null) {
            for (Map.Entry<String, String> param : configuredQueryParams.entrySet()) {
                if (param.getKey() == null || param.getKey().isBlank() || param.getValue() == null) {
                    continue;
                }
                queryParts.add(UriUtils.encodeQueryParam(param.getKey(), StandardCharsets.UTF_8)
                        + "=" + UriUtils.encodeQueryParam(param.getValue(), StandardCharsets.UTF_8));
            }
        }
        if (incomingQuery != null && !incomingQuery.isBlank()) {
            queryParts.add(incomingQuery);
        }

        StringBuilder result = new StringBuilder();
        result.append(base.getScheme()).append("://").append(base.getRawAuthority());
        result.append(combinedPath);
        if (!queryParts.isEmpty()) {
            result.append('?').append(String.join("&", queryParts));
        }
        return URI.create(result.toString());
    }

    /**
     * Rejects path traversal and encoded separators. The suffix is the raw path
     * after {@code /gateway/{targetId}}; it is already percent-encoded by the
     * servlet container.
     */
    static String validateSuffix(String suffix) {
        if (suffix == null || suffix.isEmpty() || "/".equals(suffix)) {
            return "";
        }
        String decoded;
        try {
            // "+" is a literal plus in a path, not a space.
            decoded = URLDecoder.decode(suffix.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new InvalidGatewayRequestException("The request path is not valid.");
        }
        if (decoded.indexOf('\0') >= 0 || decoded.indexOf('\\') >= 0) {
            throw new InvalidGatewayRequestException("The request path contains an unsupported character.");
        }
        for (String segment : decoded.split("/", -1)) {
            if ("..".equals(segment) || ".".equals(segment)) {
                throw new InvalidGatewayRequestException("Path traversal is not allowed.");
            }
        }
        String normalized = suffix.startsWith("/") ? suffix : "/" + suffix;
        return normalized;
    }

    static Map<String, String> copyConfiguredHeaders(Map<String, String> configured) {
        Map<String, String> result = new LinkedHashMap<>();
        if (configured == null) {
            return result;
        }
        for (Map.Entry<String, String> header : configured.entrySet()) {
            if (header.getKey() == null || header.getKey().isBlank() || header.getValue() == null) {
                continue;
            }
            result.put(header.getKey().trim(), header.getValue());
        }
        return result;
    }

    /**
     * Merges configured upstream headers with safe caller headers. Configured
     * headers always win, and the caller's gateway credentials plus hop-by-hop
     * headers are never forwarded.
     */
    static Map<String, String> mergeRequestHeaders(Map<String, String> configured,
            HttpServletRequest request, boolean forwardClientHeaders,
            String clientIdHeader, String apiKeyHeader) {
        Map<String, String> result = copyConfiguredHeaders(configured);
        if (!forwardClientHeaders || request == null) {
            return result;
        }
        Set<String> present = new java.util.HashSet<>();
        for (String name : result.keySet()) {
            present.add(name.toLowerCase(Locale.ROOT));
        }
        java.util.Enumeration<String> names = request.getHeaderNames();
        if (names == null) {
            return result;
        }
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (name == null || name.isBlank()) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (BLOCKED_REQUEST_HEADERS.contains(lower)
                    || lower.equalsIgnoreCase(clientIdHeader)
                    || lower.equalsIgnoreCase(apiKeyHeader)
                    || present.contains(lower)) {
                continue;
            }
            String value = request.getHeader(name);
            if (value == null) {
                continue;
            }
            result.put(name, value);
            present.add(lower);
        }
        return result;
    }

    static Map<String, List<String>> filterResponseHeaders(Map<String, List<String>> upstream) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (upstream == null) {
            return result;
        }
        for (Map.Entry<String, List<String>> header : upstream.entrySet()) {
            if (header.getKey() == null || header.getValue() == null) {
                continue;
            }
            String lower = header.getKey().toLowerCase(Locale.ROOT);
            if (lower.startsWith(":") || BLOCKED_RESPONSE_HEADERS.contains(lower) || GATEWAY_OWNED_HEADERS.contains(lower)
                    || lower.startsWith("x-gateway-") || lower.startsWith("x-ratelimit-")) {
                continue;
            }
            result.put(header.getKey(), List.copyOf(header.getValue()));
        }
        return result;
    }

    /** Thrown when the caller-controlled path cannot be turned into a safe URL. */
    static final class InvalidGatewayRequestException extends RuntimeException {
        InvalidGatewayRequestException(String message) {
            super(message);
        }
    }
}
