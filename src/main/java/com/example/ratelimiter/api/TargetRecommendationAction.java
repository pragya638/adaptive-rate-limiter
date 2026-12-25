package com.example.ratelimiter.api;

/** Action suggested by the per-target run-history recommendation. */
public enum TargetRecommendationAction {
    INCREASE_LIMIT,
    DECREASE_LIMIT,
    KEEP_LIMIT,
    INSUFFICIENT_DATA
}
