import os
import math
import pytest
from risk_model import (
    load_model_bundle, predict_risk, RiskModelTrainer,
    RiskPredictionResult, MODEL_FEATURES, MODEL_VERSION, DEFAULT_MODEL_PATH
)

@pytest.fixture(scope="module")
def loaded_bundle():
    return load_model_bundle(DEFAULT_MODEL_PATH)


def test_model_bundle_loading_and_version(loaded_bundle):
    assert loaded_bundle is not None
    assert loaded_bundle["model_version"] == MODEL_VERSION
    assert "model" in loaded_bundle
    assert "baseline_model" in loaded_bundle
    assert "scaler" in loaded_bundle
    assert loaded_bundle["feature_names"] == MODEL_FEATURES


def test_prediction_normal_conditions():
    normal_input = {
        "hour_of_day": 14,
        "is_weekend": 0,
        "speed_mps": 1.4,
        "nearest_risk_zone_dist_m": 1200.0,
        "is_inside_risk_zone": 0,
        "accel_mag": 9.8,
        "jerk": 1.2,
        "gyro_mag": 0.8,
        "step_freq": 1.8,
        "stationary_seconds": 15.0,
        "dist_to_frequent_place_m": 50.0,
        "is_in_frequent_place": 1,
        "route_deviation_m": 10.0
    }
    pred = predict_risk(normal_input)
    assert isinstance(pred, RiskPredictionResult)
    assert pred.risk_level in ["NORMAL", "SLIGHTLY_UNUSUAL"]
    assert pred.is_anomaly is False
    assert pred.should_escalate is False
    assert pred.model_version == MODEL_VERSION
    assert 0.0 <= pred.anomaly_score <= 0.40


def test_prediction_severe_anomaly_and_fall():
    fall_input = {
        "hour_of_day": 23,
        "is_weekend": 0,
        "speed_mps": 0.0,
        "nearest_risk_zone_dist_m": 80.0,
        "is_inside_risk_zone": 1,
        "accel_mag": 28.5,
        "jerk": 22.0,
        "gyro_mag": 9.0,
        "step_freq": 0.1,
        "stationary_seconds": 35.0,
        "dist_to_frequent_place_m": 4500.0,
        "is_in_frequent_place": 0,
        "route_deviation_m": 650.0
    }
    pred = predict_risk(fall_input)
    assert isinstance(pred, RiskPredictionResult)
    assert pred.risk_level in ["HIGH_RISK", "CRITICAL"]
    assert pred.is_anomaly is True
    assert pred.should_escalate is True
    assert pred.anomaly_score >= 0.60
    assert len(pred.contributing_factors) > 0


def test_prediction_with_missing_and_none_features():
    # Only sparse fields provided; missing values should safely fall back to neutral baselines
    sparse_input = {
        "hour_of_day": 12,
        "speed_mps": None,
        "accel_mag": None,
        # all other features omitted
    }
    pred = predict_risk(sparse_input)
    assert isinstance(pred, RiskPredictionResult)
    assert pred.is_anomaly is False
    assert pred.should_escalate is False
    assert pred.risk_level in ["NORMAL", "SLIGHTLY_UNUSUAL"]


def test_prediction_with_invalid_types_and_out_of_bounds():
    # Incompatible types, NaNs, and extreme numbers
    messy_input = {
        "hour_of_day": 999,          # will clamp to 23
        "speed_mps": -50.0,          # will clamp to 0
        "accel_mag": float("nan"),   # will fall back to neutral 9.8
        "jerk": float("inf"),        # will fall back to neutral 0.0
        "gyro_mag": "invalid_string", # will fall back to neutral 0.0
        "stationary_seconds": "120.5" # parses string float properly
    }
    pred = predict_risk(messy_input)
    assert isinstance(pred, RiskPredictionResult)
    assert 0.0 <= pred.anomaly_score <= 1.0


def test_prediction_contributing_factors():
    anomaly_input = {
        "hour_of_day": 2,
        "accel_mag": 32.0,
        "jerk": 25.0,
        "gyro_mag": 12.0,
        "stationary_seconds": 600.0,
        "dist_to_frequent_place_m": 8000.0
    }
    pred = predict_risk(anomaly_input)
    assert len(pred.contributing_factors) >= 1
    factor_names = [f["factor"] for f in pred.contributing_factors]
    assert any(name in ["accel_mag", "jerk", "stationary_seconds", "hour_of_day"] for name in factor_names)


def test_trainer_evaluation_structure():
    X, y, cols = RiskModelTrainer.generate_evaluation_benchmark(n_normal=200, n_anomaly=20)
    assert len(X) == 220
    assert len(y) == 220
    assert cols == MODEL_FEATURES
    assert sum(y == 1) == 20
    assert sum(y == 0) == 200

def test_ml_risk_predict_api_endpoint():
    from fastapi.testclient import TestClient
    from main import app
    client = TestClient(app)

    payload = {
        "hour_of_day": 23,
        "accel_mag": 27.0,
        "jerk": 18.0,
        "gyro_mag": 8.0,
        "stationary_seconds": 40.0
    }
    resp = client.post("/ml/risk-predict", json=payload)
    assert resp.status_code == 200
    data = resp.json()
    assert "anomaly_score" in data
    assert "risk_level" in data
    assert data["is_anomaly"] is True
    assert data["should_escalate"] is True
    assert data["model_version"] == MODEL_VERSION
    assert len(data["contributing_factors"]) > 0
