package com.example.ratelimiter.adaptive;

import java.time.Instant;

import org.springframework.stereotype.Component;

@Component
public class MlOnlyAnomalyStatusHolder {
    private volatile Snapshot snapshot;

    public void update(Snapshot snapshot) {
        this.snapshot = snapshot;
    }

    public Snapshot get() {
        return snapshot;
    }

    public record Snapshot(
            long windowSequence,
            Instant evaluatedAt,
            TrafficAssessment traffic,
            com.example.ratelimiter.adaptive.client.TrafficFeaturesRequest features,
            AnomalyAssessment assessment,
            String unavailableReason) {
    }
}
