package com.example.ratelimiter.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the public inbound API gateway.
 *
 * <p>The gateway exposes {@code /gateway/{targetId}/**} and forwards requests to
 * a registered target API. It reuses the existing client-identity and outbound
 * safety configuration; only the fields here are gateway specific.
 */
@ConfigurationProperties(prefix = "gateway")
public class GatewayProperties {

    /** Master switch for the inbound gateway. */
    private boolean enabled = true;

    /**
     * When true (default), the gateway requires both a client id and a matching
     * API key. Disabling this is intended only for local development.
     */
    private boolean requireClientApiKey = true;

    /** Maximum request body accepted from a gateway caller, in bytes. */
    private int maxRequestBodyBytes = 1_048_576;

    /** Whether safe end-to-end headers from the caller are forwarded upstream. */
    private boolean forwardClientHeaders = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isRequireClientApiKey() {
        return requireClientApiKey;
    }

    public void setRequireClientApiKey(boolean requireClientApiKey) {
        this.requireClientApiKey = requireClientApiKey;
    }

    public int getMaxRequestBodyBytes() {
        return maxRequestBodyBytes;
    }

    public void setMaxRequestBodyBytes(int maxRequestBodyBytes) {
        this.maxRequestBodyBytes = Math.max(1024, maxRequestBodyBytes);
    }

    public boolean isForwardClientHeaders() {
        return forwardClientHeaders;
    }

    public void setForwardClientHeaders(boolean forwardClientHeaders) {
        this.forwardClientHeaders = forwardClientHeaders;
    }
}
