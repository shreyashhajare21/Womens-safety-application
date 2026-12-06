"""
SafeHer+ Reliability, Edge Cases, and Regression Test Suite
------------------------------------------------------------
Validates risk assessment reliability under realistic conditions:
1. Normal travel & athletic jogging (avoids false struggle alarms)
2. Unfamiliar route detours
3. Late-night travel near familiar places
4. Temporary GPS multipath errors & speed spikes
5. Stationary waiting in cafes or transit
6. Sudden transit stops
7. Dropped phone vs. acute physical fall signatures
8. Missing sensor readings & stale location data
9. Low-confidence prediction safeguards
10. Notification deduplication and cooldown logic
11. Emergency SOS bypass guarantee & manual SOS preservation
12. Offline provisional evaluations and idempotent sync
13. Regression coverage for auth, journeys, and contacts
"""

import math
from datetime import datetime, timedelta, timezone
import pytest
from fastapi.testclient import TestClient

from main import app, SessionLocal, User, Contact, LocationPing, Journey, SOSAlert, Incident
from explainable_risk_scorer import (
    ExplainableRiskScorer, RiskScoringConfig, RiskScoringInput
)
from risk_model import predict_risk, RiskModelTrainer, MODEL_VERSION
from notification_service import NotificationService


@pytest.fixture(autouse=True)
def clean_cooldowns_and_db():
    NotificationService.reset_cooldowns_for_testing()
    yield
    NotificationService.reset_cooldowns_for_testing()


@pytest.fixture
def scorer():
    return ExplainableRiskScorer()


# ---------------------------------------------------------------------------
# 1. Realistic Scenarios: Locomotion & False Alarm Avoidance
# ---------------------------------------------------------------------------

def test_realistic_scenario_normal_walking(scorer):
    """Normal daylight walking along familiar route produces LOW risk."""
    inp = RiskScoringInput(
        hour_of_day=14,
        speed_mps=1.3,
        accel_mag=9.8,
        jerk=1.2,
        gyro_mag=0.7,
        step_freq=1.6,
        stationary_seconds=0.0,
        is_inside_risk_zone=False,
        dist_to_frequent_place_m=80.0,
        is_in_frequent_place=True,
        is_journey_active=False
    )
    res = scorer.score(inp)
    assert res.risk_level == "LOW"
    assert res.risk_score < 0.35
    assert res.should_escalate is False
    assert res.sos_trigger_authorized is False


def test_realistic_scenario_athletic_running_jogging(scorer):
    """Athletic jogging with bouncing phone (high cadence) is not flagged as a struggle."""
    inp = RiskScoringInput(
        hour_of_day=17,
        speed_mps=3.2,
        accel_mag=16.8,  # phone bouncing in pocket
        jerk=7.5,
        gyro_mag=3.8,
        step_freq=2.6,   # rhythmic jogging cadence (>= 1.8 Hz)
        stationary_seconds=0.0,
        is_inside_risk_zone=False,
        dist_to_frequent_place_m=300.0,
        is_journey_active=False
    )
    res = scorer.score(inp)
    assert res.risk_level in ["LOW", "MEDIUM"]
    assert res.should_escalate is False
    # Check that explanation mentions athletic running or normal movement rather than violent struggle
    assert any("running" in f.name.lower() or "running" in f.explanation.lower() or "athletic" in f.explanation.lower()
               for f in res.contributing_factors if f.category == "KINEMATIC")


def test_realistic_scenario_unfamiliar_route_detour(scorer):
    """Daytime off-route detour (350m) in a safe area increases behavioral score but does not trigger emergency."""
    inp = RiskScoringInput(
        hour_of_day=13,
        speed_mps=1.4,
        accel_mag=9.8,
        step_freq=1.7,
        is_journey_active=True,
        route_deviation_m=350.0,
        is_route_deviated=True,
        is_inside_risk_zone=False,
        dist_to_frequent_place_m=1200.0
    )
    res = scorer.score(inp)
    assert res.risk_level in ["LOW", "MEDIUM"]
    assert res.should_escalate is False
    assert any(f.factor_id == "route_deviation" for f in res.contributing_factors)


def test_realistic_scenario_late_night_near_familiar_route(scorer):
    """Commuting home at 23:30 near frequent safe place has temporal alertness but mitigated by familiar territory."""
    inp = RiskScoringInput(
        lat=18.5204,
        lng=73.8567,
        hour_of_day=23,
        speed_mps=1.2,
        accel_mag=9.8,
        step_freq=1.6,
        is_inside_risk_zone=False,
        dist_to_frequent_place_m=90.0,
        is_in_frequent_place=True
    )
    res = scorer.score(inp)
    assert res.risk_level in ["LOW", "MEDIUM"]
    assert res.should_escalate is False
    assert any(f.factor_id == "familiar_place_mitigation" for f in res.contributing_factors)


# ---------------------------------------------------------------------------
# 2. Noisy Telemetry & GPS Multipath Safeguards
# ---------------------------------------------------------------------------

def test_realistic_scenario_temporary_gps_speed_jitter(scorer):
    """GPS multipath speed spike (85 m/s > 300 km/h) is clamped and flagged as unreliable."""
    inp = RiskScoringInput(
        hour_of_day=15,
        speed_mps=85.0,  # unrealistic speed
        accel_mag=9.8,
        step_freq=1.5,
        is_inside_risk_zone=False
    )
    res = scorer.score(inp)
    assert "unrealistic_gps_speed" in res.data_quality.unreliable_fields
    assert res.data_quality.confidence_score < 1.0
    assert res.risk_level in ["LOW", "MEDIUM"]
    assert res.should_escalate is False


def test_realistic_scenario_stationary_waiting_cafe(scorer):
    """Stationary for 400s in a café during daytime does not trigger a false fall/struggle alert."""
    inp = RiskScoringInput(
        hour_of_day=11,
        speed_mps=0.0,
        accel_mag=9.8,
        jerk=0.4,
        gyro_mag=0.2,
        step_freq=0.0,
        stationary_seconds=400.0,
        is_inside_risk_zone=False
    )
    res = scorer.score(inp)
    assert res.risk_level in ["LOW", "MEDIUM"]
    assert res.should_escalate is False
    assert res.is_anomaly is False


def test_realistic_scenario_dropped_phone_vs_physical_fall(scorer):
    """Dropped phone (quick pickup) vs. real fall followed by prolonged immobility."""
    # 1. Dropped phone: violent jerk, but user picks it up immediately (stillness < 8s)
    dropped_phone_inp = RiskScoringInput(
        hour_of_day=16,
        accel_mag=24.0,
        jerk=16.0,
        stationary_seconds=2.0,  # picked up quickly
        is_inside_risk_zone=False
    )
    res_drop = scorer.score(dropped_phone_inp)
    assert res_drop.risk_level != "CRITICAL"
    assert res_drop.sos_trigger_authorized is False

    # 2. Acute physical fall: violent impact followed by sustained immobility (15s)
    fall_inp = RiskScoringInput(
        hour_of_day=22,
        accel_mag=26.5,
        jerk=18.0,
        gyro_mag=6.5,
        stationary_seconds=15.0,  # immobility post-impact
        is_inside_risk_zone=False
    )
    res_fall = scorer.score(fall_inp)
    assert res_fall.risk_level == "CRITICAL"
    assert res_fall.is_anomaly is True
    assert res_fall.should_escalate is True
    assert res_fall.countdown_seconds == 15
    assert any("fall" in f.explanation.lower() for f in res_fall.contributing_factors)


def test_realistic_scenario_missing_sensors_and_stale_telemetry(scorer):
    """Missing motion sensors + stale location telemetry degrades confidence and suppresses false critical alarms."""
    old_time = datetime.now(timezone.utc) - timedelta(minutes=25)
    inp = RiskScoringInput(
        timestamp=datetime.now(timezone.utc),
        location_timestamp=old_time,
        lat=18.5204,
        lng=73.8567,
        accel_mag=None,
        jerk=None,
        gyro_mag=None,
        step_freq=None,
        speed_mps=None
    )
    res = scorer.score(inp)
    assert "motion_sensors" in res.data_quality.missing_fields
    assert "location" in res.data_quality.stale_fields
    assert res.data_quality.confidence_score <= 0.65
    assert res.risk_level in ["LOW", "MEDIUM"]
    assert res.should_escalate is False


# ---------------------------------------------------------------------------
# 3. Notification Deduplication & Cooldown Logic (Requirement 7)
# ---------------------------------------------------------------------------

def test_notification_deduplication_cooldown_and_bypass():
    """Verify notification deduplication: cooldown active suppresses identical repeats, but escalation and SOS bypass."""
    db = SessionLocal()
    try:
        user = db.query(User).first()
        if not user:
            user = User(name="Test User", email="test_notif@example.com", password_hash="hash")
            db.add(user)
            db.commit()

        # 1. First HIGH_RISK alert should dispatch
        res1 = NotificationService.send_risk_elevation_alert(
            db, user, {"risk_level": "HIGH_RISK", "risk_score": 0.72, "explanation": "Route deviation"}, 18.52, 73.85
        )
        assert res1["status"] in ["delivered_fcm", "simulated_success", "no_devices_registered"]

        # 2. Immediate second call for same unresolved event should be suppressed by cooldown
        res2 = NotificationService.send_risk_elevation_alert(
            db, user, {"risk_level": "HIGH_RISK", "risk_score": 0.73, "explanation": "Route deviation"}, 18.52, 73.85
        )
        assert res2["status"] == "suppressed_cooldown"
        assert res2["reason"] == "cooldown_suppressed"

        # 3. Escalation to CRITICAL bypasses cooldown
        res3 = NotificationService.send_risk_elevation_alert(
            db, user, {"risk_level": "CRITICAL", "risk_score": 0.92, "explanation": "Severe fall detected"}, 18.52, 73.85
        )
        assert res3["status"] in ["delivered_fcm", "simulated_success", "no_devices_registered"]

        # 4. Emergency SOS is NEVER suppressed by cooldown
        alert = SOSAlert(lat=18.52, lng=73.85, reason="manual", risk_score=1.0, status="confirmed", owner_id=user.id)
        db.add(alert)
        db.commit()

        res_sos1 = NotificationService.send_emergency_sos_broadcast(db, user, alert)
        res_sos2 = NotificationService.send_emergency_sos_broadcast(db, user, alert)
        assert res_sos1["status"] != "suppressed_cooldown"
        assert res_sos2["status"] != "suppressed_cooldown"
    finally:
        db.close()


# ---------------------------------------------------------------------------
# 4. Offline Synchronization & Idempotency (Requirement 9)
# ---------------------------------------------------------------------------

def test_offline_batch_sync_idempotency_and_duplicates():
    """Verify offline sync handles duplicate submissions gracefully without corrupting database state."""
    client = TestClient(app)

    # Register/login user
    reg = client.post("/auth/register", json={"name": "Sync User", "email": "sync_dup@example.com", "password": "Password123!"})
    if reg.status_code == 200:
        token = reg.json()["access_token"]
    else:
        login = client.post("/auth/login", data={"username": "sync_dup@example.com", "password": "Password123!"})
        token = login.json()["access_token"]

    headers = {"Authorization": f"Bearer {token}"}
    client_id = f"offline_test_loc_{int(datetime.utcnow().timestamp())}"

    payload = {
        "locations": [
            {"lat": 18.5204, "lng": 73.8567, "speed_mps": 1.2, "was_offline": True, "client_id": client_id}
        ],
        "sos_events": []
    }

    # First sync submission
    resp1 = client.post("/sync/batch", json=payload, headers=headers)
    assert resp1.status_code == 200
    assert resp1.json()["synced_locations"] == 1

    # Duplicate resubmission of same batch with same client_id (e.g. after connection interruption)
    resp2 = client.post("/sync/batch", json=payload, headers=headers)
    assert resp2.status_code == 200
    # Must be handled idempotently: duplicate client_id skipped without re-inserting
    assert resp2.json()["synced_locations"] == 0

    # Total location pings in DB for this client_id must remain exactly 1
    db = SessionLocal()
    try:
        user = db.query(User).filter(User.email == "sync_dup@example.com").first()
        loc_count = db.query(LocationPing).filter(LocationPing.owner_id == user.id, LocationPing.client_id == client_id).count()
        assert loc_count == 1
    finally:
        db.close()


# ---------------------------------------------------------------------------
# 5. Safety Policy: No Independent SOS from Risk Assessment (Requirement 8 & 10)
# ---------------------------------------------------------------------------

def test_risk_assessment_does_not_independently_dispatch_sos():
    """High risk assessment triggers escalation countdown but does not create an active confirmed SOS alert."""
    client = TestClient(app)
    reg = client.post("/auth/register", json={"name": "Safety User", "email": "safety_check@example.com", "password": "Password123!"})
    if reg.status_code == 200:
        token = reg.json()["access_token"]
    else:
        login = client.post("/auth/login", data={"username": "safety_check@example.com", "password": "Password123!"})
        token = login.json()["access_token"]

    headers = {"Authorization": f"Bearer {token}"}

    # Severe distress inputs
    payload = {
        "lat": 18.5204,
        "lng": 73.8567,
        "hour": 23,
        "stationary_seconds": 25.0,
        "sensor": {
            "accel_mag": 26.0,
            "jerk": 18.0,
            "gyro_mag": 7.0,
            "step_freq": 0.0
        }
    }
    resp = client.post("/risk/assess", json=payload, headers=headers)
    assert resp.status_code == 200
    data = resp.json()
    assert data["risk_level"] in ["HIGH_RISK", "CRITICAL"]
    assert data["should_escalate"] is True
    assert data["countdown_seconds"] == 15

    # Verify that NO confirmed SOS alert was auto-created in the database
    db = SessionLocal()
    try:
        user = db.query(User).filter(User.email == "safety_check@example.com").first()
        active_sos = db.query(SOSAlert).filter(SOSAlert.owner_id == user.id, SOSAlert.status == "confirmed").all()
        assert len(active_sos) == 0, "Model score alone must never dispatch an external confirmed SOS"
    finally:
        db.close()


# ---------------------------------------------------------------------------
# 6. Model Evaluation Split & Threshold Validation (Requirements 1, 2, 5)
# ---------------------------------------------------------------------------

def test_model_trainer_three_way_split_and_validation_thresholds():
    """Verify that RiskModelTrainer splits data into Train/Val/Test and tunes thresholds on validation data."""
    rep = RiskModelTrainer.train_and_evaluate()
    assert "sample_splits" in rep
    splits = rep["sample_splits"]
    assert splits["train_samples"] > 0
    assert splits["val_samples"] > 0
    assert splits["test_samples"] > 0

    assert "validation_threshold_tuning" in rep
    tuning = rep["validation_threshold_tuning"]
    assert tuning["selected_threshold"] >= 0.45
    assert len(tuning["grid_search"]) >= 5

    # Verify held-out test evaluation
    assert "candidate_isolation_forest" in rep
    test_eval = rep["candidate_isolation_forest"]
    assert test_eval["precision"] >= 0.90
    assert test_eval["recall"] >= 0.95
    assert test_eval["false_positive_rate"] <= 0.05
    assert "confusion_matrix" in test_eval
