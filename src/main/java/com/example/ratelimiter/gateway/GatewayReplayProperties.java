package com.example.ratelimiter.gateway;

import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gateway.replay")
public class GatewayReplayProperties {
    /** Client IDs that are trusted server-side replay identities mapped to traffic source. */
    private Map<String, String> clientSources = new HashMap<>();
    /** Trusted display names for known registered client applications. */
    private Map<String, String> clientNames = new HashMap<>();

    public Map<String, String> getClientSources() {
        return clientSources;
    }

    public void setClientSources(Map<String, String> clientSources) {
        this.clientSources = clientSources == null ? new HashMap<>() : clientSources;
    }

    public Map<String, String> getClientNames() {
        return clientNames;
    }

    public void setClientNames(Map<String, String> clientNames) {
        this.clientNames = clientNames == null ? new HashMap<>() : clientNames;
    }
}
