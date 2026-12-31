from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from app.detector import AnomalyDetector, compute_burst_ratio, compute_rejection_rate
from app.main import app
from app.schemas import TrafficFeatures

ALPHA = 0.3
INTERVAL = 30.0


def _ewma_sequence(rates: list[float]) -> list[float]:
    values: list[float] = []
    smoothed: float | None = None
    for x in rates:
        smoothed = x if smoothed is None else ALPHA * x + (1.0 - ALPHA) * smoothed
        values.append(smoothed)
    return values


@pytest.fixture(scope="module")
def production_detector() -> AnomalyDetector:
    return AnomalyDetector(
        contamination=0.05,
        n_estimators=200,
        random_state=42,
        training_samples=2000,
        observation_interval_seconds=INTERVAL,
    ).fit()


def _patterns() -> dict[str, tuple[float, TrafficFeatures]]:
    steady_baseline = _ewma_sequence([1.0] * 20)[-1]
    decayed_baseline = 0.17421342090832037
    cases = {
        "normal": (steady_baseline, (1.0, 0.02, 30, 0)),
        "low_rate_normal": (decayed_baseline, (0.3, 0.0, 9, 0)),
        "legitimate_burst": (steady_baseline, (4.0, 0.02, 120, 0)),
        "flood": (steady_baseline, (40.0, 0.60, 1200, 900)),
    }
    features = {}
    for name, (baseline, (rate, error_rate, count, rejections)) in cases.items():
        features[name] = (
            baseline,
            TrafficFeatures(
                request_rate=rate,
                error_rate=error_rate,
                burst_ratio=compute_burst_ratio(rate, baseline),
                request_count=count,
                rejection_rate=compute_rejection_rate(rejections, count),
            ),
        )
    return features


def test_four_patterns_scores_with_real_detector(production_detector: AnomalyDetector) -> None:
    cases = _patterns()
    threshold = -production_detector._model.offset_
    print(
        f"\nALPHA={ALPHA} INTERVAL={INTERVAL} "
        f"DECISION_BOUNDARY={threshold:.9f}"
    )
    results = {}
    for name, (baseline, features) in cases.items():
        result = production_detector.predict(features)
        post_ewma = ALPHA * features.request_rate + (1.0 - ALPHA) * baseline
        results[name] = result
        print(
            f"PATTERN={name} features={features.model_dump()} "
            f"ewma_before={baseline:.9f} ewma_after={post_ewma:.9f} "
            f"score={result.anomaly_score:.9f} prediction={result.label}"
        )
    for name in ("normal", "low_rate_normal", "legitimate_burst"):
        assert results[name].is_anomaly is False
        assert results[name].anomaly_score < threshold
    assert results["flood"].is_anomaly is True
    assert results["flood"].anomaly_score > threshold


def test_fastapi_detect_returns_real_scores_for_four_patterns() -> None:
    cases = _patterns()
    with TestClient(app) as client:
        info = client.get("/model/info").json()
        print(f"\nMODEL_INFO={info}")
        for name, (_, features) in cases.items():
            response = client.post("/detect", json=features.model_dump())
            assert response.status_code == 200
            body = response.json()
            print(f"HTTP_PATTERN={name} response={body}")
            assert set(body) == {
                "is_anomaly",
                "prediction",
                "anomaly_score",
                "model",
                "model_version",
                "prediction_timestamp",
            }
            assert body["model"] == "IsolationForest"
            if name in ("normal", "low_rate_normal", "legitimate_burst"):
                assert body["prediction"] == "normal"
                assert body["is_anomaly"] is False
            if name == "flood":
                assert body["prediction"] == "anomaly"
                assert body["is_anomaly"] is True
