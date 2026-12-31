package com.example.ratelimiter.adaptive.client;

import com.fasterxml.jackson.annotation.JsonProperty;

public class TrafficFeaturesRequest {
    @JsonProperty("request_rate")
    private double requestRate;
    @JsonProperty("error_rate")
    private double errorRate;
    @JsonProperty("burst_ratio")
    private double burstRatio;
    @JsonProperty("request_count")
    private long requestCount;
    @JsonProperty("rejection_rate")
    private double rejectionRate;

    public TrafficFeaturesRequest() {
    }

    public TrafficFeaturesRequest(double requestRate, double errorRate, double burstRatio, long requestCount) {
        this(requestRate, errorRate, burstRatio, requestCount, 0.0);
    }

    public TrafficFeaturesRequest(double requestRate, double errorRate, double burstRatio,
            long requestCount, double rejectionRate) {
        this.requestRate = requestRate;
        this.errorRate = errorRate;
        this.burstRatio = burstRatio;
        this.requestCount = requestCount;
        this.rejectionRate = rejectionRate;
    }

    public double getRequestRate() {
        return requestRate;
    }

    public void setRequestRate(double requestRate) {
        this.requestRate = requestRate;
    }

    public double getErrorRate() {
        return errorRate;
    }

    public void setErrorRate(double errorRate) {
        this.errorRate = errorRate;
    }

    public double getBurstRatio() {
        return burstRatio;
    }

    public void setBurstRatio(double burstRatio) {
        this.burstRatio = burstRatio;
    }

    public long getRequestCount() {
        return requestCount;
    }

    public void setRequestCount(long requestCount) {
        this.requestCount = requestCount;
    }

    public double getRejectionRate() {
        return rejectionRate;
    }

    public void setRejectionRate(double rejectionRate) {
        this.rejectionRate = rejectionRate;
    }
}
