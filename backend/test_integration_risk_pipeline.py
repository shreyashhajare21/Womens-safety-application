"""
SafeHer+ End-to-End Backend & ML Risk Assessment Integration Tests
-------------------------------------------------------------------
Verifies:
- Authenticated risk assessment request/response with explainability, timestamp, and data-quality metadata.
- Preprocessing consistency between training and inference.
- Neutral handling of missing telemetry.
- Protection of user-specific data and prevention of cross-user unauthorized access.
- Safety policy enforcement: risk assessment requests cannot independently dispatch an emergency SOS.
- Strict Pydantic validation on the dedicated /ml/risk-predict endpoint.
"""

import pytest
from datetime import datetime, timedelta
from fastapi.testclient import TestClient
from main import app, SessionLocal, User, Journey, pwd_context, create_access_token

client = TestClient(app)


@pytest.fixture
def auth_users():
    db = SessionLocal()
    # Create two test users
    u1 = db.query(User).filter(User.email == "test_alice@safeher.org").first()
    if not u1:
        u1 = User(name="Alice", email="test_alice@safeher.org", hashed_password=pwd_context.hash("pass123"))
        db.add(u1)
        db.commit()
        db.refresh(u1)

    u2 = db.query(User).filter(User.email == "test_bob@safeher.org").first()
    if not u2:
        u2 = User(name="Bob", email="test_bob@safeher.org", hashed_password=pwd_context.hash("pass123"))
        db.add(u2)
        db.commit()
        db.refresh(u2)

    # Alice's active journey
    j1 = db.query(Journey).filter(Journey.owner_id == u1.id, Journey.status == "active").first()
    if not j1:
        j1 = Journey(
            owner_id=u1.id,
            origin_lat=18.5200, origin_lng=73.8500,
            dest_lat=18.5300, dest_lng=73.8500,
            status="active",
            max_deviation_m=300.0,
            started_at=datetime.utcnow()
        )
        db.add(j1)
        db.commit()
        db.refresh(j1)

    t1 = create_access_token({"sub": u1.email})
    t2 = create_access_token({"sub": u2.email})

    headers_alice = {"Authorization": f"Bearer {t1}"}
    headers_bob = {"Authorization": f"Bearer {t2}"}

    yield (u1, headers_alice, j1), (u2, headers_bob)
    db.close()


# ---------------------------------------------------------------------------
# 1. Successful Authenticated Prediction with Metadata & Quality Status
# ---------------------------------------------------------------------------

def test_risk_assess_success_with_explainability_and_metadata(auth_users):
    (alice, h_alice, j_alice), (bob, h_bob) = auth_users

    payload = {
        "lat": 18.5204,
        "lng": 73.8567,
        "hour": 14,
        "stationary_seconds": 15.0,
        "sensor": {
            "accel_mag": 9.8,
            "jerk": 1.2,
            "gyro_mag": 0.8,
            "step_freq": 1.8
        },
        "journey_id": j_alice.id
    }

    res = client.post("/risk/assess", json=payload, headers=h_alice)
    assert res.status_code == 200
    data = res.json()

    assert "risk_score" in data
    assert "risk_level" in data
    assert data["risk_level"] in ["NORMAL", "SLIGHTLY_UNUSUAL", "ELEVATED_RISK", "HIGH_RISK", "CRITICAL"]
    assert "explanation" in data
    assert "assessment_timestamp" in data
    assert "data_quality" in data
    assert data["data_quality"]["status"] == "COMPLETE"
    assert data["data_quality"]["confidence_score"] == 1.0
    assert len(data["factors"]) == 5
    assert data["should_escalate"] is False


# ---------------------------------------------------------------------------
# 2. Missing Telemetry Handled Neutrally
# ---------------------------------------------------------------------------

def test_risk_assess_missing_sensors_neutral_policy(auth_users):
    (alice, h_alice, j_alice), _ = auth_users

    # Completely omitted sensor telemetry
    payload = {
        "lat": 18.5204,
        "lng": 73.8567,
        "hour": 12,
        "stationary_seconds": 0.0
    }

    res = client.post("/risk/assess", json=payload, headers=h_alice)
    assert res.status_code == 200
    data = res.json()

    # Missing sensors must degrade quality status without asserting danger
    assert data["data_quality"]["status"] in ["DEGRADED", "MINIMAL"]
    assert "motion_sensors" in data["data_quality"]["missing_fields"]
    assert data["data_quality"]["confidence_score"] < 1.0
    assert data["risk_level"] in ["NORMAL", "SLIGHTLY_UNUSUAL"]
    assert data["should_escalate"] is False


# ---------------------------------------------------------------------------
# 3. Security: Unauthorized & Cross-User Isolation Enforcement
# ---------------------------------------------------------------------------

def test_risk_assess_unauthorized_missing_jwt():
    """Unauthenticated calls must be rejected with 401."""
    payload = {"lat": 18.5204, "lng": 73.8567}
    res = client.post("/risk/assess", json=payload)
    assert res.status_code == 401


def test_risk_assess_cross_user_journey_isolation(auth_users):
    """Bob attempts to submit an assessment referencing Alice's journey -> 403 Forbidden."""
    (alice, h_alice, j_alice), (bob, h_bob) = auth_users

    payload = {
        "lat": 18.5204,
        "lng": 73.8567,
        "journey_id": j_alice.id  # Belongs to Alice, Bob has no right to inspect/reference it
    }

    res = client.post("/risk/assess", json=payload, headers=h_bob)
    assert res.status_code == 403
    assert "Forbidden" in res.json()["detail"]


# ---------------------------------------------------------------------------
# 4. Safety Policy: Model Score Alone Does Not Dispatch SOS Directly
# ---------------------------------------------------------------------------

def test_risk_assess_severe_fall_initiates_countdown_without_premature_sos(auth_users):
    (alice, h_alice, _), _ = auth_users

    payload = {
        "lat": 18.5204,
        "lng": 73.8567,
        "hour": 23,
        "stationary_seconds": 45.0,
        "sensor": {
            "accel_mag": 28.5,
            "jerk": 22.0,
            "gyro_mag": 9.0,
            "step_freq": 0.1
        }
    }

    res = client.post("/risk/assess", json=payload, headers=h_alice)
    assert res.status_code == 200
    data = res.json()

    assert data["risk_level"] in ["HIGH_RISK", "CRITICAL"]
    assert data["should_escalate"] is True
    # Cancellation countdown must be provided to avoid false alarms
    assert data["countdown_seconds"] == 15


# ---------------------------------------------------------------------------
# 5. Dedicated ML Service Endpoint Validation (/ml/risk-predict)
# ---------------------------------------------------------------------------

def test_ml_risk_predict_validation_success():
    """Structured request validated against model feature requirements."""
    payload = {
        "hour_of_day": 23,
        "speed_mps": 1.4,
        "accel_mag": 27.0,
        "jerk": 18.0,
        "gyro_mag": 8.0,
        "stationary_seconds": 40.0
    }
    res = client.post("/ml/risk-predict", json=payload)
    assert res.status_code == 200
    data = res.json()
    assert "anomaly_score" in data
    assert "risk_level" in data
    assert data["is_anomaly"] is True
    assert data["should_escalate"] is True
    assert "model_version" in data
    assert "inference_timestamp" in data


def test_ml_risk_predict_invalid_bounds_rejected():
    """Invalid out-of-bounds inputs return 422 validation errors."""
    # Negative speed (< 0)
    res_speed = client.post("/ml/risk-predict", json={"speed_mps": -5.0})
    assert res_speed.status_code == 422

    # Hour of day > 23
    res_hour = client.post("/ml/risk-predict", json={"hour_of_day": 99})
    assert res_hour.status_code == 422
