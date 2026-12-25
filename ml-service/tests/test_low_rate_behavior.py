"""Reproducible characterization of Isolation Forest behaviour on live-like traffic.

The frozen production model (contamination=0.05, n_estimators=200,
random_state=42, training_samples=2000, 30s window) is intentionally unchanged
here. These tests document the verified root cause of low-rate false positives:
the *training* burst_ratio baseline is an independent ~20 req/s log-normal,
while *inference* (Java MetricsToFeaturesMapper) uses EWMA of the same traffic
stream. When calm traffic lets EWMA decay to ~0.02-0.04 req/s, a handful of
requests per 30s yields burst_ratio ~2.7-3.6, which sits above the p95 of the
normal training burst_ratio (~2.19). The model therefore labels a 3-request
window as anomalous (score ~0.61 > threshold ~0.575).

No thresholds, contamination, training data, or research-paper claims are
modified by this test module.
"""

from __future__ import annotations

import json
from pathlib import Path

import numpy as np
import pytest

from app.detector import AnomalyDetector, compute_burst_ratio
from app.schemas import TrafficFeatures


@pytest.fixture()
def frozen_detector() -> AnomalyDetector:
    return AnomalyDetector(
        contamination=0.05,
        n_estimators=200,
        random_state=42,
        training_samples=2000,
        observation_interval_seconds=30.0,
    ).fit()


def _features(rate: float, error_rate: float, ewma: float, count: int) -> TrafficFeatures:
    return TrafficFeatures(
        request_rate=rate,
        error_rate=error_rate,
        burst_ratio=compute_burst_ratio(rate, ewma),
        request_count=count,
    )


def test_frozen_model_matches_documented_evaluation_profile(frozen_detector: AnomalyDetector) -> None:
    profile_path = (
        Path(__file__).resolve().parents[2] / "evaluation" / "profile-freeze.json"
    )
    profile = json.loads(profile_path.read_text(encoding="utf-8"))["model"]
    assert frozen_detector.contamination == pytest.approx(profile["contamination"])
    assert frozen_detector.n_estimators == profile["n_estimators"]
    assert frozen_detector.random_state == profile["random_state"]
    assert frozen_detector.training_samples == profile["training_samples"]
    assert frozen_detector.observation_interval_seconds == pytest.approx(
        profile["observation_interval_seconds"]
    )


def test_normal_idle_low_steady_and_recovery_are_scored_normal(
    frozen_detector: AnomalyDetector,
) -> None:
    cases = {
        "normal_20rps": _features(20.0, 0.02, 20.0, 600),
        "idle": _features(0.0, 0.0, 0.02, 0),
        "low_steady_0.1rps": _features(0.1, 0.0, 0.1, 3),
        "low_recovery_0.03rps": _features(0.0333, 0.0, 0.05, 1),
    }
    for name, features in cases.items():
        result = frozen_detector.predict(features)
        assert result.is_anomaly is False, f"{name} unexpectedly flagged: {result}"


def test_low_rate_relative_spike_reproduces_the_observed_false_positive(
    frozen_detector: AnomalyDetector,
) -> None:
    threshold = -frozen_detector._model.offset_
    # Exact EWMA/current-rate pair from the recorded live decision
    # 2026-12-24T08:09:47.777Z (score=0.610).
    live_like = _features(0.10001, 0.0, 0.0369955, 3)
    result = frozen_detector.predict(live_like)
    assert live_like.request_rate < 0.2
    assert live_like.burst_ratio == pytest.approx(2.703, abs=0.01)
    assert result.anomaly_score > threshold
    assert result.anomaly_score == pytest.approx(0.610, abs=0.02)
    assert result.is_anomaly is True

    # Same phenomenon with 4 requests / 30s against decayed EWMA 0.037.
    calm_four = _features(4.0 / 30.0, 0.0, 0.037, 4)
    calm_result = frozen_detector.predict(calm_four)
    assert calm_result.anomaly_score > threshold
    assert calm_result.is_anomaly is True

    # Even ratios below 2.0 cross the frozen threshold when absolute rate is tiny
    # (live decisions 2026-12-24T09:14:43.087Z and 09:15:13.154Z, scores 0.580/0.581).
    for rate, ewma, count, expected_score in (
        (0.0667, 0.03542, 2, 0.580),
        (0.1000, 0.05480, 3, 0.581),
    ):
        near_threshold = _features(rate, 0.0, ewma, count)
        result = frozen_detector.predict(near_threshold)
        assert near_threshold.burst_ratio < 2.0
        assert result.anomaly_score == pytest.approx(expected_score, abs=0.005)
        assert result.is_anomaly is True


def test_genuine_burst_and_error_heavy_traffic_remain_anomalous(
    frozen_detector: AnomalyDetector,
) -> None:
    normal = frozen_detector.predict(_features(20.0, 0.02, 20.0, 600))
    burst = frozen_detector.predict(_features(60.0, 0.04, 20.0, 1800))
    error_heavy = frozen_detector.predict(_features(20.0, 0.50, 20.0, 600))
    extreme = frozen_detector.predict(_features(800.0, 0.95, 20.0, 24000))
    assert burst.anomaly_score > normal.anomaly_score
    assert error_heavy.anomaly_score > normal.anomaly_score
    assert all(r.is_anomaly for r in (burst, error_heavy, extreme))


def test_training_burst_ratio_distribution_explains_the_shift(
    frozen_detector: AnomalyDetector,
) -> None:
    data = frozen_detector.generate_synthetic_normal_data()
    training_burst = data[:, 2]
    training_baseline_p01 = 20.0 * np.exp(-2.3263 * 0.4)
    assert np.percentile(training_burst, 95) < 2.5
    assert (training_burst > 3.0).mean() < 0.02
    # Inference EWMA can decay far below the lowest training baseline (~8 req/s).
    assert compute_burst_ratio(0.10001, 0.0369955) > np.percentile(training_burst, 95)
    assert training_baseline_p01 > 7.0


def test_false_positive_is_single_shot_not_caused_by_accumulated_telemetry(
    frozen_detector: AnomalyDetector,
) -> None:
    first = frozen_detector.predict(_features(0.10001, 0.0, 0.0369955, 3))
    second = frozen_detector.predict(_features(0.10001, 0.0, 0.0369955, 3))
    idle = frozen_detector.predict(_features(0.0, 0.0, 0.02, 0))
    again = frozen_detector.predict(_features(0.10001, 0.0, 0.0369955, 3))
    assert first.anomaly_score == pytest.approx(second.anomaly_score)
    assert first.anomaly_score == pytest.approx(again.anomaly_score)
    assert first.is_anomaly is True
    assert idle.is_anomaly is False
