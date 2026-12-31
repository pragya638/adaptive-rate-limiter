"""Post-fix behaviour of the Isolation Forest on live-like traffic.

The model is trained on a deterministic sequential stream whose EWMA baseline
uses the same ``alpha = 0.3`` formula as the Java gateway, over the documented
normal range (0.2-1.5 req/s steady, idle windows, and 3-5x low-error bursts).
These tests assert behavioural outcomes without hardcoding anomaly scores.
"""

from __future__ import annotations

import numpy as np
import pytest

from app.detector import (
    EWMA_ALPHA,
    AnomalyDetector,
    compute_burst_ratio,
)

INTERVAL = 30.0


@pytest.fixture()
def production_detector() -> AnomalyDetector:
    return AnomalyDetector(
        contamination=0.05,
        n_estimators=200,
        random_state=42,
        training_samples=2000,
        observation_interval_seconds=INTERVAL,
    ).fit()


def _features(
    rate: float,
    error_rate: float,
    ewma: float,
    count: int,
    rejection_rate: float = 0.0,
):
    from app.schemas import TrafficFeatures

    return TrafficFeatures(
        request_rate=rate,
        error_rate=error_rate,
        burst_ratio=compute_burst_ratio(rate, ewma),
        request_count=count,
        rejection_rate=rejection_rate,
    )


def test_training_uses_sequential_ewma_and_real_operating_range(
    production_detector: AnomalyDetector,
) -> None:
    assert EWMA_ALPHA == pytest.approx(0.3)
    data = production_detector.generate_synthetic_normal_data()
    steady = data[(data[:, 3] > 0) & (data[:, 2] <= 2.0) & (data[:, 4] < 0.05)]

    assert np.any(data[:, 3] == 0.0)
    assert np.min(steady[:, 0]) >= 0.0
    assert np.percentile(steady[:, 0], 95) <= 4.0
    assert np.all((data[:, 1] >= 0.0) & (data[:, 1] <= 1.0))
    assert np.all((data[:, 4] >= 0.0) & (data[:, 4] <= 1.0))
    assert np.percentile(data[:, 2], 99) > 3.0


def test_idle_low_steady_recovery_and_legitimate_burst_are_normal(
    production_detector: AnomalyDetector,
) -> None:
    threshold = -production_detector._model.offset_
    cases = {
        "idle": _features(0.0, 0.0, 0.02, 0),
        "low_steady_0.1rps": _features(0.1, 0.0, 0.1, 3),
        "low_rate_after_ewma_decay": _features(0.10001, 0.0, 0.0369955, 3),
        "low_recovery_0.03rps": _features(0.0333, 0.0, 0.05, 1),
        "normal_steady_1rps": _features(1.0, 0.02, 1.0, 30),
        "legitimate_4x_burst": _features(4.0, 0.02, 1.0, 120),
    }
    for name, features in cases.items():
        result = production_detector.predict(features)
        assert result.is_anomaly is False, f"{name} unexpectedly flagged: {result}"
        assert result.anomaly_score < threshold, f"{name} crossed boundary: {result}"


def test_high_rejection_and_flood_traffic_are_anomalous(
    production_detector: AnomalyDetector,
) -> None:
    threshold = -production_detector._model.offset_
    cases = {
        "high_rejection": _features(1.0, 0.02, 1.0, 30, rejection_rate=0.75),
        "flood": _features(40.0, 0.60, 1.0, 1200, rejection_rate=0.75),
    }
    for name, features in cases.items():
        result = production_detector.predict(features)
        assert result.is_anomaly is True, f"{name} not flagged: {result}"
        assert result.anomaly_score > threshold, f"{name} below boundary: {result}"


def test_rejection_rate_is_independent_of_error_rate(
    production_detector: AnomalyDetector,
) -> None:
    clean = production_detector.predict(_features(1.0, 0.02, 1.0, 30, rejection_rate=0.0))
    rejected = production_detector.predict(_features(1.0, 0.02, 1.0, 30, rejection_rate=0.9))
    assert rejected.anomaly_score > clean.anomaly_score
    assert clean.is_anomaly is False
    assert rejected.is_anomaly is True
