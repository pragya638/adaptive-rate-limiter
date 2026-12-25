package com.example.ratelimiter.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.management")
public class ManagementSecurityProperties {

    private boolean enabled = false;
    private String apiKey = "";
    private String apiKeyHeader = "X-Management-Key";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
    }

    public String getApiKeyHeader() {
        return apiKeyHeader;
    }

    public void setApiKeyHeader(String apiKeyHeader) {
        this.apiKeyHeader = apiKeyHeader == null || apiKeyHeader.isBlank()
                ? "X-Management-Key"
                : apiKeyHeader.trim();
    }
}
