package com.example.ratelimiter.adaptive;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

@Validated
@ConfigurationProperties(prefix = "ml-service")
public class MlServiceProperties {
    @NotBlank
    private String baseUrl = "http://127.0.0.1:8000";

    @Min(1)
    private int connectTimeoutMs = 500;

    @Min(1)
    private int readTimeoutMs = 1000;

    private boolean enabled = true;

    private final EvaluationOnly evaluationOnly = new EvaluationOnly();

    public static class EvaluationOnly {
        /**
         * Phase 3 ML-only path: evaluate completed traffic windows and expose
         * predictions without applying any rate-limit decision.
         */
        private boolean enabled = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public EvaluationOnly getEvaluationOnly() {
        return evaluationOnly;
    }
}
