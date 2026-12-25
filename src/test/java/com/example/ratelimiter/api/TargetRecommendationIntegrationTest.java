package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
class TargetRecommendationIntegrationTest {

    private static final Instant STARTED_AT = Instant.parse("2026-01-01T00:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ApiTargetRepository targetRepository;

    @Autowired
    private TrafficRunRepository runRepository;

    @Autowired
    private TrafficRunSampleRepository sampleRepository;

    @Autowired
    private TargetRecommendationService service;

    @BeforeEach
    void cleanState() {
        sampleRepository.deleteAll();
        runRepository.deleteAll();
        targetRepository.deleteAll();
    }

    @Test
    void recommendsIncreaseWhenLocalLimitRejectsHealthyTraffic() {
        ApiTarget target = createTarget(10);
        seedRun(target.getId(), 10, 5, 0, 0, STARTED_AT);

        TargetRecommendationDto recommendation = service.recommend(target.getId());

        assertThat(recommendation.action()).isEqualTo(TargetRecommendationAction.INCREASE_LIMIT);
        assertThat(recommendation.reasonCode()).isEqualTo("LOCAL_REJECTIONS");
        assertThat(recommendation.currentLimit().maxRequests()).isEqualTo(10);
        assertThat(recommendation.recommendedLimit().maxRequests()).isEqualTo(12);
        assertThat(recommendation.runsAnalyzed()).isEqualTo(1);
        assertThat(recommendation.attempts()).isEqualTo(10);
        assertThat(recommendation.rejectedRequests()).isEqualTo(5);
        assertThat(recommendation.rejectionRate()).isEqualTo(0.5);
        assertThat(recommendation.upstreamRateLimited()).isZero();
        assertThat(recommendation.failedRequests()).isZero();
    }

    @Test
    void recommendsDecreaseWhenUpstreamReturnsRateLimit() {
        ApiTarget target = createTarget(10);
        seedRun(target.getId(), 10, 0, 2, 0, STARTED_AT);

        TargetRecommendationDto recommendation = service.recommend(target.getId());

        assertThat(recommendation.action()).isEqualTo(TargetRecommendationAction.DECREASE_LIMIT);
        assertThat(recommendation.reasonCode()).isEqualTo("UPSTREAM_RATE_LIMITED");
        assertThat(recommendation.recommendedLimit().maxRequests()).isEqualTo(8);
        assertThat(recommendation.recommendedLimit().burstCapacity()).isEqualTo(8);
        assertThat(recommendation.upstreamRateLimited()).isEqualTo(2);
    }

    @Test
    void recommendsDecreaseWhenTargetFailuresAreHigh() {
        ApiTarget target = createTarget(10);
        seedRun(target.getId(), 10, 0, 0, 3, STARTED_AT);

        TargetRecommendationDto recommendation = service.recommend(target.getId());

        assertThat(recommendation.action()).isEqualTo(TargetRecommendationAction.DECREASE_LIMIT);
        assertThat(recommendation.reasonCode()).isEqualTo("TARGET_FAILURES");
        assertThat(recommendation.failureRate()).isEqualTo(0.3);
        assertThat(recommendation.recommendedLimit().maxRequests()).isEqualTo(8);
    }

    @Test
    void keepsLimitForHealthyTrafficAndInsufficientHistory() {
        ApiTarget target = createTarget(10);
        assertThat(service.recommend(target.getId()).action())
                .isEqualTo(TargetRecommendationAction.INSUFFICIENT_DATA);

        seedRun(target.getId(), 10, 0, 0, 0, STARTED_AT);

        TargetRecommendationDto recommendation = service.recommend(target.getId());
        assertThat(recommendation.action()).isEqualTo(TargetRecommendationAction.KEEP_LIMIT);
        assertThat(recommendation.reasonCode()).isEqualTo("WITHIN_EXPECTED_RANGE");
        assertThat(recommendation.recommendedLimit().maxRequests()).isEqualTo(10);
    }

    @Test
    void analyzesOnlyLatestFiveCompletedRuns() {
        ApiTarget target = createTarget(10);
        for (int index = 0; index < 6; index++) {
            seedRun(target.getId(), 10, 0, 0, 0, STARTED_AT.plusSeconds(index));
        }
        seedRunningRun(target.getId(), STARTED_AT.plusSeconds(20));

        TargetRecommendationDto recommendation = service.recommend(target.getId());

        assertThat(recommendation.runsAnalyzed()).isEqualTo(5);
        assertThat(recommendation.attempts()).isEqualTo(50);
    }

    @Test
    void recommendationEndpointIsReadOnlyAndApplyEndpointUpdatesLimit() throws Exception {
        ApiTarget target = createTarget(10);
        seedRun(target.getId(), 10, 5, 0, 0, STARTED_AT);
        TargetRecommendationDto recommendation = service.recommend(target.getId());

        mockMvc.perform(get("/api/apis/{id}/recommendation", target.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.action").value("INCREASE_LIMIT"))
                .andExpect(jsonPath("$.currentLimit.maxRequests").value(10))
                .andExpect(jsonPath("$.recommendedLimit.maxRequests").value(12))
                .andExpect(jsonPath("$.rationale").isNotEmpty());

        assertThat(targetRepository.findById(target.getId()).orElseThrow().getLimitMaxRequests())
                .isEqualTo(10);

        mockMvc.perform(post("/api/apis/{id}/recommendation/apply", target.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(applyBody(recommendation)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.limit.maxRequests").value(12))
                .andExpect(jsonPath("$.limit.burstCapacity").value(10));

        assertThat(targetRepository.findById(target.getId()).orElseThrow().getLimitMaxRequests())
                .isEqualTo(12);
    }

    @Test
    void applyRejectsStaleRecommendationSnapshot() throws Exception {
        ApiTarget target = createTarget(10);
        seedRun(target.getId(), 10, 5, 0, 0, STARTED_AT);
        TargetRecommendationDto stale = service.recommend(target.getId());

        seedRun(target.getId(), 10, 0, 5, 0, STARTED_AT.plusSeconds(10));

        mockMvc.perform(post("/api/apis/{id}/recommendation/apply", target.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(applyBody(stale)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").isNotEmpty());

        assertThat(targetRepository.findById(target.getId()).orElseThrow().getLimitMaxRequests())
                .isEqualTo(10);
    }

    @Test
    void unknownTargetReturnsNotFound() throws Exception {
        mockMvc.perform(get("/api/apis/{id}/recommendation", 999_999L))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/apis/{id}/recommendation/apply", 999_999L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(applyBody(new TargetRecommendationDto(
                                999_999L,
                                "Unknown",
                                TargetRecommendationAction.INCREASE_LIMIT,
                                new TargetLimitDto("FIXED_WINDOW", 10, 60, 10),
                                new TargetLimitDto("FIXED_WINDOW", 12, 60, 10),
                                "LOCAL_REJECTIONS",
                                "test",
                                1,
                                10,
                                5,
                                5,
                                0,
                                0,
                                0.5,
                                0.0,
                                0.0,
                                12,
                                null,
                                STARTED_AT))))
                .andExpect(status().isNotFound());
    }

    private String applyBody(TargetRecommendationDto recommendation) throws Exception {
        return objectMapper.writeValueAsString(new TargetRecommendationApplyRequest(
                recommendation.currentLimit(),
                recommendation.recommendedLimit(),
                recommendation.latestRunId()));
    }

    private ApiTarget createTarget(int maxRequests) {
        ApiTarget target = new ApiTarget(
                "Recommendation target",
                TargetMethod.GET,
                "https://example.com/health");
        target.setLimitAlgorithm(TargetLimitAlgorithm.TOKEN_BUCKET);
        target.setLimitMaxRequests(maxRequests);
        target.setLimitWindowSeconds(10);
        target.setLimitBurstCapacity(maxRequests);
        target.setCreatedAt(STARTED_AT);
        target.setUpdatedAt(STARTED_AT);
        return targetRepository.save(target);
    }

    private void seedRun(Long targetId, int attempts, int rejected, int upstream, int failed,
            Instant startedAt) {
        TrafficRunEntity run = new TrafficRunEntity(
                UUID.randomUUID().toString(),
                targetId,
                "Recommendation target",
                TrafficRunMode.STATIC,
                TrafficPattern.NORMAL,
                TrafficSource.PROFILE_SIMULATION,
                attempts,
                100,
                1,
                0,
                null,
                10,
                10,
                startedAt);
        int remainingUpstream = upstream;
        int remainingFailed = failed;
        for (int index = 1; index <= attempts; index++) {
            boolean denied = index <= rejected;
            if (denied) {
                run.record(new TrafficRunSampleDto(
                        index,
                        startedAt,
                        TrafficSource.PROFILE_SIMULATION,
                        TrafficRunOutcome.GATEWAY_RATE_LIMITED,
                        false,
                        0,
                        0,
                        false,
                        1,
                        10,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null), false);
                continue;
            }
            boolean isUpstream = remainingUpstream > 0;
            if (isUpstream) {
                remainingUpstream--;
            }
            boolean isFailed = !isUpstream && remainingFailed > 0;
            if (isFailed) {
                remainingFailed--;
            }
            TrafficRunOutcome outcome = isUpstream ? TrafficRunOutcome.UPSTREAM_RATE_LIMITED
                    : isFailed ? TrafficRunOutcome.UPSTREAM_SERVER_ERROR
                    : TrafficRunOutcome.UPSTREAM_SUCCESS;
            run.record(new TrafficRunSampleDto(
                    index,
                    startedAt,
                    TrafficSource.PROFILE_SIMULATION,
                    outcome,
                    true,
                    isUpstream ? 429 : isFailed ? 500 : 200,
                    50,
                    isUpstream,
                    0,
                    10,
                    null,
                    null,
                    null,
                    null,
                    null,
                    isFailed ? "failure" : null), !isUpstream && !isFailed);
        }
        run.complete(startedAt.plusSeconds(1));
        runRepository.save(run);
    }

    private void seedRunningRun(Long targetId, Instant startedAt) {
        runRepository.save(new TrafficRunEntity(
                UUID.randomUUID().toString(),
                targetId,
                "Recommendation target",
                TrafficRunMode.STATIC,
                TrafficPattern.NORMAL,
                TrafficSource.PROFILE_SIMULATION,
                100,
                100,
                1,
                0,
                null,
                10,
                10,
                startedAt));
    }
}
