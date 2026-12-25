package com.example.ratelimiter.gateway;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.api.InvalidTargetException;
import com.example.ratelimiter.api.PinnedHttpClient;
import com.example.ratelimiter.api.PinnedHttpClient.PinnedResponse;
import com.example.ratelimiter.api.SsrfGuard;
import com.example.ratelimiter.api.SsrfGuard.ResolvedTarget;
import com.example.ratelimiter.api.TargetMethod;

/**
 * Executes inbound gateway requests against a registered upstream.
 *
 * <p>Unlike the administrative {@code OutboundHttpClient}, this forwarder keeps
 * the upstream status line, headers and raw body so the gateway can relay them
 * to the caller. The same safety rules apply: http/https only, per-hop SSRF
 * validation on redirects, a response cap and bounded timeouts.
 */
@Component
public class GatewayForwarder {

    private static final Logger log = LoggerFactory.getLogger(GatewayForwarder.class);
    private static final int MAX_HEADER_VALUE_LENGTH = 8192;

    private static final Set<String> RESTRICTED_REQUEST_HEADERS = Set.of(
            "accept-encoding",
            "connection",
            "content-length",
            "expect",
            "host",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade");

    private final SsrfGuard ssrfGuard;
    private final PinnedHttpClient pinnedHttpClient;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final int maxRedirects;

    public GatewayForwarder(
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

    public GatewayResponse forward(TargetMethod method, URI target, Map<String, String> headers, byte[] body) {
        long start = System.nanoTime();
        try {
            ResolvedTarget current = ssrfGuard.resolve(target);
            TargetMethod currentMethod = method;
            byte[] currentBody = body;
            int redirects = 0;

            while (true) {
                PinnedResponse response = pinnedHttpClient.send(
                        current,
                        currentMethod,
                        sanitizedHeaders(headers),
                        currentBody,
                        connectTimeout,
                        requestTimeout,
                        maxResponseBytes);
                int status = response.status();

                if (isRedirect(status)) {
                    Optional<String> location = firstHeader(response.headers(), "location");
                    if (location.isEmpty()) {
                        return new GatewayResponse(status, response.headers(), new byte[0],
                                false, elapsedMs(start), status == 429, redirects, null);
                    }
                    if (redirects >= maxRedirects) {
                        return GatewayResponse.failure(elapsedMs(start),
                                "Exceeded the maximum of " + maxRedirects + " redirects.");
                    }
                    URI next = current.uri().resolve(location.get());
                    try {
                        ssrfGuard.validateRedirect(next);
                    } catch (InvalidTargetException ex) {
                        return GatewayResponse.failure(elapsedMs(start),
                                "Blocked redirect target: " + ex.getMessage());
                    }
                    if (status == 303 || ((status == 301 || status == 302) && isBodyMethod(currentMethod))) {
                        currentMethod = TargetMethod.GET;
                        currentBody = null;
                    }
                    current = ssrfGuard.resolve(next);
                    redirects++;
                    continue;
                }

                return new GatewayResponse(status, response.headers(), response.body(), response.truncated(),
                        elapsedMs(start), status == 429, redirects, null);
            }
        } catch (InvalidTargetException ex) {
            return GatewayResponse.failure(elapsedMs(start), ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return GatewayResponse.failure(elapsedMs(start), "Invalid request: " + ex.getMessage());
        } catch (IOException ex) {
            log.debug("Gateway forward to {} failed: {}", target, ex.getMessage());
            return GatewayResponse.failure(elapsedMs(start), "The upstream target could not be reached.");
        } catch (RuntimeException ex) {
            log.debug("Gateway forward to {} failed unexpectedly", target, ex);
            return GatewayResponse.failure(elapsedMs(start), "The upstream target could not be reached.");
        }
    }

    private Map<String, String> sanitizedHeaders(Map<String, String> headers) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers == null) {
            return result;
        }
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String name = header.getKey();
            String value = header.getValue();
            if (name == null || name.isBlank() || value == null) {
                continue;
            }
            if (RESTRICTED_REQUEST_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (containsControlCharacters(name) || containsControlCharacters(value)
                    || value.length() > MAX_HEADER_VALUE_LENGTH) {
                throw new InvalidTargetException("Header '" + name + "' contains invalid characters.");
            }
            result.put(name, value);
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

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean isBodyMethod(TargetMethod method) {
        return method.sendsBody();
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
