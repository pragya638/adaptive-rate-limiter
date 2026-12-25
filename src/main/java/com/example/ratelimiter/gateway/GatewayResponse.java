package com.example.ratelimiter.gateway;

import java.util.List;
import java.util.Map;

/**
 * Immutable upstream response returned by {@link GatewayForwarder}.
 *
 * <p>{@code status == 0} together with a non-null {@code error} signals that no
 * HTTP response was received (connection failure, timeout or a blocked target).
 */
public record GatewayResponse(
        int status,
        Map<String, List<String>> headers,
        byte[] body,
        boolean truncated,
        long latencyMs,
        boolean upstreamRateLimited,
        int redirectCount,
        String error) {

    public GatewayResponse {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        body = body == null ? new byte[0] : body;
    }

    public static GatewayResponse failure(long latencyMs, String error) {
        return new GatewayResponse(0, Map.of(), new byte[0], false, latencyMs, false, 0, error);
    }
}
