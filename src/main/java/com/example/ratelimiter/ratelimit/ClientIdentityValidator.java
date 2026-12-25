package com.example.ratelimiter.ratelimit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.stereotype.Component;

import com.example.ratelimiter.config.ClientIdentityProperties;
import com.example.ratelimiter.config.RateLimitProperties;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Lightweight server-side check that an explicit client id is trusted. Absent
 * or unsafe ids continue to use the connection identity instead.
 */
@Component
public class ClientIdentityValidator {

    private final RateLimitProperties rateLimitProperties;
    private final ClientIdentityProperties identityProperties;

    public ClientIdentityValidator(RateLimitProperties rateLimitProperties,
            ClientIdentityProperties identityProperties) {
        this.rateLimitProperties = rateLimitProperties;
        this.identityProperties = identityProperties;
    }

    public boolean isTrusted(HttpServletRequest request) {
        if (!identityProperties.isEnabled()) {
            return true;
        }
        String header = request.getHeader(rateLimitProperties.getClientIdHeader());
        String clientId = ClientKey.sanitize(header);
        if (clientId == null) {
            // Missing/blank/unsafe explicit id falls back to remote address identity.
            return true;
        }
        if (identityProperties.getHeaderOnlyClients().contains(clientId)) {
            return true;
        }
        String expected = identityProperties.getApiKeys().get(clientId);
        if (expected == null || expected.isBlank()) {
            return false;
        }
        String provided = request.getHeader(identityProperties.getApiKeyHeader());
        if (provided == null || provided.isBlank()) {
            return false;
        }
        // Constant-time comparison; do not log key material.
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }
}
