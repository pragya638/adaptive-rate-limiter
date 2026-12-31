"""Shared pytest fixtures for the ml-service test suite."""

from __future__ import annotations

import pytest

from app.detector import AnomalyDetector


@pytest.fixture()
def fitted_detector() -> AnomalyDetector:
    """A detector fitted on the deterministic synthetic normal traffic."""
    detector = AnomalyDetector(
        contamination=0.05, n_estimators=150, random_state=42, training_samples=1500
    )
    return detector.fit()


# A clearly typical window: close to the centre of the documented normal data.
# The default observation interval is 30 seconds, so 30 requests == 1 req/s.
NORMAL_SAMPLE = {
    "request_rate": 1.0,
    "error_rate": 0.02,
    "burst_ratio": 1.0,
    "request_count": 30,
    "rejection_rate": 0.0,
}

# A deliberately extreme flood window: high rate, high error and high rejection.
# 1,200 requests over 30 seconds == 40 req/s, 900 of them HTTP 429.
UNUSUAL_SAMPLE = {
    "request_rate": 40.0,
    "error_rate": 0.60,
    "burst_ratio": 40.0,
    "request_count": 1200,
    "rejection_rate": 0.75,
}

# Shared cross-language contract fixture. The Java
# MetricsToFeaturesMapperTest asserts exactly the same outputs for its
# equivalent (window_count=25, window_duration=50s, error_rate=0.2, ewma=10).
SHARED_WINDOW_CONTRACT = {
    "request_count": 25,
    "error_count": 5,
    "rejection_count": 0,
    "baseline_rate": 10.0,
    "interval_seconds": 50.0,
    "expected_request_rate": 0.5,
    "expected_error_rate": 0.2,
    "expected_burst_ratio": 0.05,
    "expected_rejection_rate": 0.0,
}
