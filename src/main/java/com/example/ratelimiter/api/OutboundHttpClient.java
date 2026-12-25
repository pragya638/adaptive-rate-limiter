package com.example.ratelimiter.api;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

import com.example.ratelimiter.api.PinnedHttpClient.PinnedResponse;
import com.example.ratelimiter.api.SsrfGuard.ResolvedTarget;

/**
 * Executes outbound requests against user-registered target APIs.
 *
 * <p>Safety properties:
 * <ul>
 *   <li>Only http/https, validated by {@link SsrfGuard}.</li>
 *   <li>Redirects are followed manually (never automatically) and each hop is
 *       re-validated.</li>
 *   <li>Response bodies are capped to avoid memory exhaustion.</li>
 *   <li>Connect and request timeouts bound the call.</li>
 * </ul>
 */
@Component
public class OutboundHttpClient {

    private static final Logger log = LoggerFactory.getLogger(OutboundHttpClient.class);
    private static final int MAX_HEADER_VALUE_LENGTH = 8192;

    private final SsrfGuard ssrfGuard;
    private final PinnedHttpClient pinnedHttpClient;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final int maxRedirects;

    public OutboundHttpClient(
            SsrfGuard ssrfGuard,
            PinnedHttpClient pinnedHttpClient,
            @Value("${app.outbound.connect-timeout:5s}") Duration connectTimeout,
            @Value("${app.outbound.request-timeout:15s}") Duration requestTimeout,
            @Value("${app.outbound.max-response-bytes:1048576}") int maxResponseBytes,
            @Value("${app.outbound.max-redirects:5}") int maxRedirects) {
        this.ssrfGuard = ssrfGuard;
        this.pinnedHttpClient = pinnedHttpClient;
        this.connectTimeout = connectTimeout;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = Math.max(1024, maxResponseBytes);
        this.maxRedirects = Math.max(0, maxRedirects);
    }

    public HttpExecutionResult execute(
            TargetMethod method,
            String url,
            Map<String, String> headers,
            Map<String, String> queryParams,
            String body) {
        long start = System.nanoTime();
        try {
            URI target = ssrfGuard.validate(url);
            target = appendQueryParams(target, queryParams);

            ResolvedTarget current = ssrfGuard.resolve(target);
            TargetMethod currentMethod = method;
            byte[] currentBody = bodyBytes(method, body);
            int redirects = 0;

            while (true) {
                PinnedResponse response = pinnedHttpClient.send(
                        current,
                        currentMethod,
                        sanitizedHeaders(headers, currentMethod, body),
                        currentBody,
                        connectTimeout,
                        requestTimeout,
                        maxResponseBytes);
                int status = response.status();

                if (isRedirect(status)) {
                    Optional<String> location = firstHeader(response.headers(), "location");
                    if (location.isEmpty()) {
                        return resultFromEmptyResponse(status, response, start, redirects);
                    }
                    if (redirects >= maxRedirects) {
                        return HttpExecutionResult.failure(elapsedMs(start),
                                "Exceeded the maximum of " + maxRedirects + " redirects.");
                    }
                    URI next;
                    try {
                        next = current.uri().resolve(location.get());
                    } catch (IllegalArgumentException ex) {
                        return HttpExecutionResult.failure(elapsedMs(start),
                                "Invalid redirect location: " + location.get());
                    }
                    try {
                        ssrfGuard.validateRedirect(next);
                    } catch (InvalidTargetException ex) {
                        return HttpExecutionResult.failure(elapsedMs(start),
                                "Blocked redirect target: " + ex.getMessage());
                    }
                    if (status == 303 || ((status == 301 || status == 302) && isBodyMethod(currentMethod))) {
                        currentMethod = TargetMethod.GET;
                        currentBody = new byte[0];
                    }
                    current = ssrfGuard.resolve(next);
                    redirects++;
                    continue;
                }

                return readResponse(status, response, start, redirects);
            }
        } catch (InvalidTargetException ex) {
            return HttpExecutionResult.failure(elapsedMs(start), ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return HttpExecutionResult.failure(elapsedMs(start), "Invalid request: " + ex.getMessage());
        } catch (IOException ex) {
            log.debug("Outbound request to {} failed: {}", url, ex.getMessage());
            return HttpExecutionResult.failure(elapsedMs(start), "Request failed: " + ex.getMessage());
        } catch (RuntimeException ex) {
            log.debug("Outbound request to {} failed unexpectedly", url, ex);
            return HttpExecutionResult.failure(elapsedMs(start), "Request failed: " + ex.getMessage());
        }
    }

    private byte[] bodyBytes(TargetMethod method, String body) {
        if (body == null || body.isEmpty() || method == TargetMethod.GET) {
            return new byte[0];
        }
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, String> sanitizedHeaders(
            Map<String, String> headers, TargetMethod method, String body) {
        Map<String, String> result = new LinkedHashMap<>();
        boolean contentTypeSet = false;
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                String name = header.getKey();
                String value = header.getValue();
                if (name == null || name.isBlank() || value == null) {
                    continue;
                }
                if (containsControlCharacters(name) || containsControlCharacters(value)
                        || value.length() > MAX_HEADER_VALUE_LENGTH) {
                    throw new InvalidTargetException("Header '" + name + "' contains invalid characters.");
                }
                result.put(name, value);
                if ("content-type".equalsIgnoreCase(name)) {
                    contentTypeSet = true;
                }
            }
        }
        if (!contentTypeSet && bodyBytes(method, body).length > 0) {
            result.put("Content-Type", "application/json");
        }
        return result;
    }

    private static boolean containsControlCharacters(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                return true;
            }
        }
        return false;
    }

    private HttpExecutionResult readResponse(
            int status, PinnedResponse response, long start, int redirects) {
        String contentType = firstHeader(response.headers(), "content-type").orElse(null);
        Charset charset = resolveCharset(contentType);
        String body = new String(response.body(), charset);
        boolean ok = status >= 200 && status < 300;
        return new HttpExecutionResult(
                status,
                reasonPhrase(status),
                ok,
                body,
                response.truncated(),
                contentType,
                elapsedMs(start),
                status == 429,
                redirects,
                null);
    }

    private HttpExecutionResult resultFromEmptyResponse(
            int status, PinnedResponse response, long start, int redirects) {
        return new HttpExecutionResult(
                status,
                reasonPhrase(status),
                status >= 200 && status < 300,
                "",
                false,
                firstHeader(response.headers(), "content-type").orElse(null),
                elapsedMs(start),
                status == 429,
                redirects,
                null);
    }

    private static URI appendQueryParams(URI base, Map<String, String> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) {
            return base;
        }
        String fragment = base.getRawFragment();
        String full = base.toString();
        String withoutFragment = fragment == null
                ? full
                : full.substring(0, full.length() - fragment.length() - 1);

        StringBuilder builder = new StringBuilder(withoutFragment);
        boolean hasQuery = base.getRawQuery() != null && !base.getRawQuery().isEmpty();
        for (Map.Entry<String, String> param : queryParams.entrySet()) {
            if (param.getKey() == null || param.getKey().isBlank() || param.getValue() == null) {
                continue;
            }
            builder.append(hasQuery ? '&' : '?');
            hasQuery = true;
            builder.append(UriUtils.encodeQueryParam(param.getKey(), StandardCharsets.UTF_8));
            builder.append('=');
            builder.append(UriUtils.encodeQueryParam(param.getValue(), StandardCharsets.UTF_8));
        }
        if (fragment != null) {
            builder.append('#').append(fragment);
        }
        try {
            return new URI(builder.toString());
        } catch (java.net.URISyntaxException ex) {
            throw new InvalidTargetException("Target URL and query parameters could not be combined.", ex);
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean isBodyMethod(TargetMethod method) {
        return method == TargetMethod.POST || method == TargetMethod.PUT
                || method == TargetMethod.PATCH || method == TargetMethod.DELETE;
    }

    private static Charset resolveCharset(String contentType) {
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String trimmed = part.trim();
                if (trimmed.toLowerCase().startsWith("charset=")) {
                    try {
                        return Charset.forName(trimmed.substring("charset=".length()).trim());
                    } catch (RuntimeException ignored) {
                        return StandardCharsets.UTF_8;
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static String reasonPhrase(int status) {
        HttpStatus resolved = HttpStatus.resolve(status);
        return resolved != null ? resolved.getReasonPhrase() : "";
    }

    private static Optional<String> firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) {
            return Optional.empty();
        }
        for (Map.Entry<String, List<String>> header : headers.entrySet()) {
            if (header.getKey() != null && header.getKey().equalsIgnoreCase(name)
                    && header.getValue() != null && !header.getValue().isEmpty()) {
                return Optional.ofNullable(header.getValue().get(0));
            }
        }
        return Optional.empty();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
