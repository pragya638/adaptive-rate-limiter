package com.example.ratelimiter.api;

import java.time.Clock;
import java.util.List;
import java.util.Objects;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Derives advisory per-target limit recommendations from completed traffic runs.
 *
 * <p>The heuristic is deliberately conservative and explainable: upstream
 * rate-limit responses or repeated target failures reduce the limit, high
 * local-rejection rates with healthy upstream responses increase it, and
 * everything else keeps the current limit. A recommendation is only applied
 * through the explicit {@link #apply(Long)} path.
 */
@Service
public class TargetRecommendationService {

    static final int ANALYSIS_RUN_LIMIT = 5;
    static final int MIN_ATTEMPTS = 10;
    static final double INCREASE_STEP = 0.20;
    static final double DECREASE_STEP = 0.20;
    static final double REJECTION_INCREASE_THRESHOLD = 0.20;
    static final double FAILURE_DECREASE_THRESHOLD = 0.20;
    static final double HEALTHY_FAILURE_CEILING = 0.05;

    private final ApiTargetService targetService;
    private final TrafficRunRepository runRepository;
    private final Clock clock;

    public TargetRecommendationService(ApiTargetService targetService,
            TrafficRunRepository runRepository,
            Clock clock) {
        this.targetService = targetService;
        this.runRepository = runRepository;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public TargetRecommendationDto recommend(Long targetId) {
        ApiTargetDto target = targetService.get(targetId);
        TargetLimitConfig current = toConfig(target.limit());
        List<TrafficRunEntity> runs = runRepository.findByTargetIdOrderByStartedAtDesc(targetId)
                .stream()
                .filter(run -> run.getStatus() == TrafficRunStatus.COMPLETED)
                .limit(ANALYSIS_RUN_LIMIT)
                .toList();

        Evidence evidence = Evidence.from(runs);
        Decision decision = decide(current, evidence);

        return new TargetRecommendationDto(
                target.id(),
                target.name(),
                decision.action(),
                TargetLimitDto.from(current),
                TargetLimitDto.from(decision.recommended()),
                decision.reasonCode(),
                decision.rationale(),
                evidence.runsAnalyzed(),
                evidence.attempts(),
                evidence.allowedRequests(),
                evidence.rejectedRequests(),
                evidence.upstreamRateLimited(),
                evidence.failedRequests(),
                evidence.rejectionRate(),
                evidence.upstreamRateLimitRate(),
                evidence.failureRate(),
                evidence.averageLatencyMs(),
                evidence.latestRunId(),
                clock.instant());
    }

    @Transactional
    public ApiTargetDto apply(Long targetId, TargetRecommendationApplyRequest request) {
        if (request == null || request.expectedCurrentLimit() == null
                || request.expectedRecommendedLimit() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A current recommendation snapshot is required.");
        }
        TargetRecommendationDto recommendation = recommend(targetId);
        if (!request.expectedCurrentLimit().equals(recommendation.currentLimit())
                || !request.expectedRecommendedLimit().equals(recommendation.recommendedLimit())
                || !Objects.equals(request.expectedLatestRunId(), recommendation.latestRunId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Recommendation changed. Refresh it before applying.");
        }
        TargetLimitConfig recommended = toConfig(recommendation.recommendedLimit());
        if (recommended.equals(toConfig(recommendation.currentLimit()))) {
            return targetService.get(targetId);
        }
        return targetService.applyLimit(targetId, recommended);
    }

    private Decision decide(TargetLimitConfig current, Evidence evidence) {
        if (evidence.runsAnalyzed() == 0) {
            return Decision.insufficient(current, "No completed traffic runs are available for this target yet.");
        }
        if (evidence.attempts() < MIN_ATTEMPTS) {
            return Decision.insufficient(current, "At least " + MIN_ATTEMPTS
                    + " completed attempts are needed before recommending a limit change.");
        }
        if (evidence.upstreamRateLimited() > 0) {
            return decrease(current, "UPSTREAM_RATE_LIMITED",
                    "Recent runs observed " + evidence.upstreamRateLimited()
                            + " upstream rate-limit response(s). Decrease the outbound limit by "
                            + percent(DECREASE_STEP) + " to reduce pressure on the target.");
        }
        if (evidence.failureRate() >= FAILURE_DECREASE_THRESHOLD) {
            return decrease(current, "TARGET_FAILURES",
                    percent(evidence.failureRate()) + " of allowed requests failed in recent runs. "
                            + "Decrease the outbound limit by " + percent(DECREASE_STEP)
                            + " while the target is unhealthy.");
        }
        if (evidence.rejectionRate() >= REJECTION_INCREASE_THRESHOLD
                && evidence.failureRate() <= HEALTHY_FAILURE_CEILING) {
            return increase(current, "LOCAL_REJECTIONS",
                    percent(evidence.rejectionRate()) + " of attempts were denied by the local limit "
                            + "without upstream rate limiting or a high failure rate. Increase the "
                            + "outbound limit by " + percent(INCREASE_STEP)
                            + " to use available capacity.");
        }
        return Decision.keep(current, "WITHIN_EXPECTED_RANGE",
                "Recent runs show no upstream rate limiting, a low failure rate, and a rejection "
                        + "rate below " + percent(REJECTION_INCREASE_THRESHOLD)
                        + ". Keep the current limit.");
    }

    private static Decision decrease(TargetLimitConfig current, String reasonCode, String rationale) {
        int nextMax = Math.max(1, current.maxRequests()
                - Math.max(1, (int) Math.ceil(current.maxRequests() * DECREASE_STEP)));
        if (nextMax == current.maxRequests()) {
            return Decision.keep(current, "AT_MINIMUM_LIMIT",
                    "The current limit is already at the minimum, so no decrease is possible. "
                            + rationale);
        }
        return new Decision(
                TargetRecommendationAction.DECREASE_LIMIT,
                withMax(current, nextMax),
                reasonCode,
                rationale);
    }

    private static Decision increase(TargetLimitConfig current, String reasonCode, String rationale) {
        int nextMax = Math.min(TargetLimitConfig.MAX_REQUESTS_LIMIT,
                current.maxRequests()
                        + Math.max(1, (int) Math.ceil(current.maxRequests() * INCREASE_STEP)));
        if (nextMax == current.maxRequests()) {
            return Decision.keep(current, "AT_MAXIMUM_LIMIT",
                    "The current limit is already at the maximum, so no increase is possible. "
                            + rationale);
        }
        return new Decision(
                TargetRecommendationAction.INCREASE_LIMIT,
                withMax(current, nextMax),
                reasonCode,
                rationale);
    }

    private static TargetLimitConfig withMax(TargetLimitConfig current, int maxRequests) {
        int burst = current.burstCapacity();
        if (current.algorithm() == TargetLimitAlgorithm.TOKEN_BUCKET) {
            burst = Math.min(burst, maxRequests);
        }
        return new TargetLimitConfig(
                current.algorithm(),
                maxRequests,
                current.windowSeconds(),
                burst);
    }

    private static TargetLimitConfig toConfig(TargetLimitDto limit) {
        return new TargetLimitConfig(
                TargetLimitAlgorithm.parse(limit.algorithm()),
                limit.maxRequests(),
                limit.windowSeconds(),
                limit.burstCapacity());
    }

    private static String percent(double value) {
        return Math.round(value * 100) + "%";
    }

    private record Decision(
            TargetRecommendationAction action,
            TargetLimitConfig recommended,
            String reasonCode,
            String rationale) {

        static Decision keep(TargetLimitConfig current, String reasonCode, String rationale) {
            return new Decision(
                    TargetRecommendationAction.KEEP_LIMIT,
                    current,
                    reasonCode,
                    rationale);
        }

        static Decision insufficient(TargetLimitConfig current, String rationale) {
            return new Decision(
                    TargetRecommendationAction.INSUFFICIENT_DATA,
                    current,
                    "INSUFFICIENT_DATA",
                    rationale);
        }
    }

    private record Evidence(
            int runsAnalyzed,
            int attempts,
            int allowedRequests,
            int rejectedRequests,
            int upstreamRateLimited,
            int failedRequests,
            double rejectionRate,
            double upstreamRateLimitRate,
            double failureRate,
            long averageLatencyMs,
            String latestRunId) {

        static Evidence from(List<TrafficRunEntity> runs) {
            int attempts = 0;
            int allowed = 0;
            int rejected = 0;
            int upstream = 0;
            int failed = 0;
            long totalLatency = 0;
            for (TrafficRunEntity run : runs) {
                attempts += run.getCompletedRequests();
                allowed += run.getAllowedRequests();
                rejected += run.getRejectedRequests();
                upstream += run.getUpstreamRateLimited();
                failed += run.getFailedRequests();
                totalLatency += run.getTotalLatencyMs();
            }
            double rejectionRate = attempts == 0 ? 0.0 : (double) rejected / attempts;
            double upstreamRate = allowed == 0 ? 0.0 : (double) upstream / allowed;
            double failureRate = allowed == 0 ? 0.0 : (double) failed / allowed;
            long averageLatency = allowed == 0 ? 0 : totalLatency / allowed;
            String latestRunId = runs.isEmpty() ? null : runs.get(0).getId();
            return new Evidence(
                    runs.size(),
                    attempts,
                    allowed,
                    rejected,
                    upstream,
                    failed,
                    rejectionRate,
                    upstreamRate,
                    failureRate,
                    averageLatency,
                    latestRunId);
        }
    }
}
