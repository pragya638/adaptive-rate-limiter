package com.example.ratelimiter.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Advisory recommendations for a target's outbound static limit.
 *
 * <p>The read endpoint never changes configuration. The apply endpoint is the
 * only explicit mutation and is excluded from the inbound demo limiter.
 */
@RestController
@RequestMapping("/api/apis")
public class TargetRecommendationController {

    private final TargetRecommendationService service;

    public TargetRecommendationController(TargetRecommendationService service) {
        this.service = service;
    }

    @GetMapping("/{targetId}/recommendation")
    public TargetRecommendationDto recommend(@PathVariable Long targetId) {
        return service.recommend(targetId);
    }

    @PostMapping("/{targetId}/recommendation/apply")
    public ApiTargetDto apply(
            @PathVariable Long targetId,
            @RequestBody TargetRecommendationApplyRequest request) {
        return service.apply(targetId, request);
    }
}
