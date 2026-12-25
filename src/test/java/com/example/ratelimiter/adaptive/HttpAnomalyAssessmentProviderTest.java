package com.example.ratelimiter.adaptive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.example.ratelimiter.adaptive.client.AnomalyServiceClient;
import com.example.ratelimiter.adaptive.client.DetectResponseDto;
import com.example.ratelimiter.adaptive.client.TrafficFeaturesRequest;
import com.example.ratelimiter.adaptive.mapping.MetricsToFeaturesMapper;
import com.example.ratelimiter.observability.MlEvaluationTracker;

@ExtendWith(MockitoExtension.class)
class HttpAnomalyAssessmentProviderTest {

    @Mock
    private AnomalyServiceClient client;

    private MlEvaluationTracker evaluationTracker;
    private HttpAnomalyAssessmentProvider provider;

    @BeforeEach
    void setUp() {
        evaluationTracker = new MlEvaluationTracker(
                Clock.fixed(Instant.parse("2026-01-01T10:00:00Z"), ZoneOffset.UTC));
        provider = new HttpAnomalyAssessmentProvider(client, new MetricsToFeaturesMapper(), evaluationTracker);
    }

    @Test
    @DisplayName("successful ML responses are mapped to an available assessment")
    void mapsSuccessfulResponse() throws Exception {
        DetectResponseDto response = new DetectResponseDto();
        response.setIsAnomaly(true);
        response.setAnomalyScore(0.42);
        response.setPrediction("anomaly");
        response.setModel("IsolationForest");
        when(client.detect(any(TrafficFeaturesRequest.class))).thenReturn(response);

        AnomalyAssessment assessment = provider.assess(traffic());

        assertThat(assessment.isAvailable()).isTrue();
        assertThat(assessment.isAnomalous()).isTrue();
        assertThat(assessment.getAnomalyScore()).isEqualTo(0.42);
        assertThat(assessment.getPrediction()).isEqualTo("anomaly");
        assertThat(assessment.getModel()).isEqualTo("IsolationForest");
        assertThat(evaluationTracker.getLastSuccessAt()).isEqualTo(Instant.parse("2026-01-01T10:00:00Z"));
        assertThat(evaluationTracker.getLastFailureAt()).isNull();
        verify(client).detect(any(TrafficFeaturesRequest.class));
    }

    @Test
    @DisplayName("transport failures return an unavailable assessment")
    void transportFailureReturnsUnavailable() throws Exception {
        when(client.detect(any(TrafficFeaturesRequest.class))).thenThrow(new IOException("connection refused"));

        AnomalyAssessment assessment = provider.assess(traffic());

        assertThat(assessment.isAvailable()).isFalse();
        assertThat(assessment.isAnomalous()).isFalse();
        assertThat(evaluationTracker.getLastSuccessAt()).isNull();
        assertThat(evaluationTracker.getLastFailureAt()).isEqualTo(Instant.parse("2026-01-01T10:00:00Z"));
        assertThat(evaluationTracker.getLastFailureDetail()).contains("IOException");
    }

    @Test
    @DisplayName("unavailable ML assessments drive the conservative engine fallback without increasing the limit")
    void unavailableAssessmentDrivesConservativeFallback() throws Exception {
        when(client.detect(any(TrafficFeaturesRequest.class))).thenThrow(new IOException("connection refused"));
        AdaptiveDecisionEngine engine = new AdaptiveDecisionEngine(
                new AdaptiveEngineProperties(),
                Clock.fixed(Instant.parse("2026-01-01T10:00:00Z"), ZoneOffset.UTC));

        AnomalyAssessment assessment = provider.assess(traffic());
        AdaptiveDecision decision = engine.evaluate(traffic(), assessment);

        assertThat(assessment.isAvailable()).isFalse();
        assertThat(decision.getAction()).isEqualTo(DecisionAction.KEEP_LIMIT);
        assertThat(decision.getReasonCode()).isEqualTo("ANOMALY_UNAVAILABLE_CONSERVATIVE_FALLBACK");
        assertThat(decision.getProposedLimit()).isEqualTo(engine.getCurrentLimit());
        assertThat(engine.getCurrentLimit()).isEqualTo(100);
    }

    @Test
    @DisplayName("invalid ML responses return an unavailable assessment")
    void invalidResponseReturnsUnavailable() throws Exception {
        DetectResponseDto response = new DetectResponseDto();
        when(client.detect(any(TrafficFeaturesRequest.class))).thenReturn(response);

        assertThat(provider.assess(traffic()).isAvailable()).isFalse();
        assertThat(evaluationTracker.getLastFailureAt()).isEqualTo(Instant.parse("2026-01-01T10:00:00Z"));
        assertThat(evaluationTracker.getLastFailureDetail()).contains("invalid detection response");
    }

    @Test
    @DisplayName("interrupted calls preserve the interrupt flag and return unavailable")
    void interruptedCallReturnsUnavailable() throws Exception {
        when(client.detect(any(TrafficFeaturesRequest.class))).thenThrow(new InterruptedException("interrupted"));

        assertThatCode(() -> {
            AnomalyAssessment assessment = provider.assess(traffic());
            assertThat(assessment.isAvailable()).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            Thread.interrupted();
        }).doesNotThrowAnyException();
    }

    private TrafficAssessment traffic() {
        return new TrafficAssessment(10.0, 9.0, 0.01, 100L, 99L, 1L);
    }
}
