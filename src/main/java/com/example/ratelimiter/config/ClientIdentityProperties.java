package com.example.ratelimiter.config;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "rate-limit.client-identity")
public class ClientIdentityProperties {

    private boolean enabled = true;
    private String apiKeyHeader = "X-API-Key";
    private Map<String, String> apiKeys = new HashMap<>();
    private Set<String> headerOnlyClients = new HashSet<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getApiKeyHeader() {
        return apiKeyHeader;
    }

    public void setApiKeyHeader(String apiKeyHeader) {
        this.apiKeyHeader = apiKeyHeader;
    }

    public Map<String, String> getApiKeys() {
        return apiKeys;
    }

    public void setApiKeys(Map<String, String> apiKeys) {
        this.apiKeys = apiKeys == null ? new HashMap<>() : apiKeys;
    }

    public Set<String> getHeaderOnlyClients() {
        return headerOnlyClients;
    }

    public void setHeaderOnlyClients(Set<String> headerOnlyClients) {
        this.headerOnlyClients = headerOnlyClients == null ? new HashSet<>() : headerOnlyClients;
    }
}
