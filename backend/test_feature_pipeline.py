import os
import uuid
import pytest
from datetime import datetime, timedelta
import tempfile

from main import (
    app, SessionLocal, User, LocationPing, Journey, FrequentPlace, RiskZone,
    Incident, SensorReading, pwd_context
)
from feature_pipeline import (
    RawObservation, DataValidator, PrivacyProtector, FeatureExtractor,
    LeakageGuard, DatasetExporter, DataQualityReporter, build_features_for_user,
    SCHEMA_VERSION
)

@pytest.fixture
def db_session():
    db = SessionLocal()
    yield db
    db.close()

@pytest.fixture
def test_user(db_session):
    u = User(
        name="Pipeline Test User",
        email=f"pipelinetest_{uuid.uuid4().hex[:6]}@safeher.test",
        hashed_password=pwd_context.hash("pipelinepass")
    )
    db_session.add(u)
    db_session.commit()
    db_session.refresh(u)
    return u


# ===========================================================================
# 1. DATA VALIDATION TESTS
# ===========================================================================

def test_validator_valid_observation():
    obs = RawObservation(
        user_id=1,
        lat=18.5204,
        lng=73.8567,
        timestamp=datetime.utcnow(),
        speed_mps=1.5,
        sensor=SensorReading(accel_mag=9.8, jerk=1.0, gyro_mag=0.5, step_freq=1.8),
        stationary_seconds=10.0
    )
    is_valid, issues = DataValidator.validate_observation(obs)
    assert is_valid is True
    assert len([i for i in issues if i.rejected]) == 0

def test_validator_invalid_coordinates():
    # Latitude > 90
    bad_lat = RawObservation(user_id=1, lat=95.0, lng=73.85, timestamp=datetime.utcnow())
    is_valid, issues = DataValidator.validate_observation(bad_lat)
    assert is_valid is False
    assert any("Latitude" in i.issue for i in issues)

    # Longitude < -180
    bad_lng = RawObservation(user_id=1, lat=18.52, lng=-185.0, timestamp=datetime.utcnow())
    is_valid, issues = DataValidator.validate_observation(bad_lng)
    assert is_valid is False
    assert any("Longitude" in i.issue for i in issues)

def test_validator_negative_speed_and_sensor_bounds():
    # Negative speed
    bad_speed = RawObservation(user_id=1, lat=18.52, lng=73.85, timestamp=datetime.utcnow(), speed_mps=-5.0)
    is_valid, issues = DataValidator.validate_observation(bad_speed)
    assert is_valid is False
    assert any("Negative speed" in i.issue for i in issues)

    # Impossible sensor values
    bad_sensor = RawObservation(
        user_id=1, lat=18.52, lng=73.85, timestamp=datetime.utcnow(),
        sensor=SensorReading(accel_mag=250.0, jerk=0.0, gyro_mag=0.0, step_freq=0.0)
    )
    is_valid, issues = DataValidator.validate_observation(bad_sensor)
    assert is_valid is False
    assert any("accel_mag" in i.field for i in issues)


# ===========================================================================
# 2. FEATURE EXTRACTION & MISSING DATA HANDLING
# ===========================================================================

def test_feature_extraction_with_complete_sensors(db_session, test_user):
    obs = RawObservation(
        user_id=test_user.id,
        lat=18.5204,
        lng=73.8567,
        timestamp=datetime(2026, 10, 19, 14, 30, 0),
        speed_mps=2.2,
        was_offline=False,
        sensor=SensorReading(accel_mag=10.2, jerk=1.5, gyro_mag=0.6, step_freq=1.9),
        stationary_seconds=0.0
    )
    feats = FeatureExtractor.extract_features(db_session, obs, test_user)

    # Verify schema and metadata
    assert feats["schema_version"] == SCHEMA_VERSION
    assert feats["hour_of_day"] == 14
    assert feats["time_of_day_bin"] == "afternoon"
    assert feats["speed_mps"] == 2.2
    assert feats["was_offline"] == 0

    # Group B Movement features
    assert feats["has_sensor_data"] == 1
    assert feats["accel_mag"] == 10.2
    assert "movement_anomaly_score" in feats

    # Group C Behavioral features
    assert "dist_to_frequent_place_m" in feats
    assert "is_in_frequent_place" in feats

    # Group D Historical features & labels
    assert feats["has_verified_threat_label"] is False
    assert feats["verified_threat_label"] is None
    assert "rule_based_risk_score" in feats

def test_missing_sensor_data_neutral_policy(db_session, test_user):
    # Observation WITHOUT any sensor hardware connected
    obs = RawObservation(
        user_id=test_user.id,
        lat=18.5204,
        lng=73.8567,
        timestamp=datetime.utcnow(),
        sensor=None,
        stationary_seconds=0.0
    )
    feats = FeatureExtractor.extract_features(db_session, obs, test_user)

    # Missing sensor must NOT imply danger
    assert feats["has_sensor_data"] == 0
    assert feats["accel_mag"] == 9.8  # neutral gravity baseline
    assert feats["jerk"] == 0.0
    assert feats["movement_anomaly_score"] == 0.0
    assert feats["is_movement_anomaly"] == 0
    assert feats["is_stillness_post_impact"] == 0


# ===========================================================================
# 3. LEAKAGE PREVENTION & TEMPORAL BOUNDARY
# ===========================================================================

def test_temporal_leakage_guard(db_session, test_user):
    t0 = datetime.utcnow() - timedelta(hours=2)
    t_obs = datetime.utcnow() - timedelta(hours=1)
    t_future = datetime.utcnow()  # future relative to t_obs

    # Past incident (should be included in historical features at t_obs)
    past_inc = Incident(
        owner_id=test_user.id,
        kind="risk_assessment",
        risk_level="HIGH_RISK",
        risk_score=0.75,
        timestamp=t0
    )
    # Future incident (should NEVER be included at t_obs)
    future_inc = Incident(
        owner_id=test_user.id,
        kind="risk_assessment",
        risk_level="CRITICAL",
        risk_score=0.99,
        timestamp=t_future
    )
    db_session.add_all([past_inc, future_inc])
    db_session.commit()

    obs = RawObservation(
        user_id=test_user.id,
        lat=18.5204,
        lng=73.8567,
        timestamp=t_obs
    )
    feats = FeatureExtractor.extract_features(db_session, obs, test_user)

    # Must only reflect the past incident
    assert feats["past_assessments_24h_count"] == 1
    assert abs(feats["past_avg_risk_score_24h"] - 0.75) < 1e-3

def test_journey_grouped_splitting_prevents_leakage():
    # Observations from Journey A, Journey B, and Journey C
    records = [
        {"anon_journey_id": "journey_A", "val": 1},
        {"anon_journey_id": "journey_A", "val": 2},
        {"anon_journey_id": "journey_B", "val": 3},
        {"anon_journey_id": "journey_B", "val": 4},
        {"anon_journey_id": "journey_C", "val": 5},
    ]

    train, val, test = LeakageGuard.partition_by_journey_or_user(records, 0.60, 0.20, 0.20)
    train_journeys = {r["anon_journey_id"] for r in train}
    val_journeys = {r["anon_journey_id"] for r in val}
    test_journeys = {r["anon_journey_id"] for r in test}

    # No journey should overlap between splits
    assert train_journeys.isdisjoint(val_journeys)
    assert train_journeys.isdisjoint(test_journeys)
    assert val_journeys.isdisjoint(test_journeys)


# ===========================================================================
# 4. PRIVACY & PSEUDONYMIZATION
# ===========================================================================

def test_privacy_pseudonymization_and_coarsening(db_session, test_user):
    obs = RawObservation(
        user_id=test_user.id,
        lat=18.5204321,
        lng=73.8567123,
        timestamp=datetime.utcnow()
    )
    feats = FeatureExtractor.extract_features(db_session, obs, test_user, coarsen_coordinates=True)

    # Identifiers must be anonymized hashes
    assert feats["anon_user_id"].startswith("anon_user_")
    assert test_user.email not in str(feats)
    assert test_user.name not in str(feats)

    # Coarsened coordinates
    assert feats["coarse_lat"] == 18.52
    assert feats["coarse_lng"] == 73.86


# ===========================================================================
# 5. DATASET EXPORT & QUALITY REPORTING
# ===========================================================================

def test_dataset_export_and_quality_summary(db_session, test_user):
    with tempfile.TemporaryDirectory() as tmp_dir:
        # Create 2 sample observations
        obs1 = RawObservation(user_id=test_user.id, lat=18.52, lng=73.85, timestamp=datetime.utcnow(), speed_mps=1.0)
        obs2 = RawObservation(user_id=test_user.id, lat=18.53, lng=73.86, timestamp=datetime.utcnow(), speed_mps=2.0)

        f1 = FeatureExtractor.extract_features(db_session, obs1, test_user)
        f2 = FeatureExtractor.extract_features(db_session, obs2, test_user)

        csv_path, meta_path = DatasetExporter.export_to_csv([f1, f2], tmp_dir, filename_prefix="test_export")

        assert os.path.exists(csv_path)
        assert os.path.exists(meta_path)

        # Inspect generated CSV
        with open(csv_path, "r", encoding="utf-8") as f:
            lines = f.readlines()
            assert len(lines) == 3  # header + 2 rows
            assert "anon_user_id" in lines[0]
            assert "has_verified_threat_label" in lines[0]

        # Inspect generated metadata
        import json
        with open(meta_path, "r", encoding="utf-8") as f:
            meta = json.load(f)
            assert meta["record_count"] == 2
            assert meta["schema_version"] == SCHEMA_VERSION
            assert "numeric_distributions" in meta["quality_summary"]

def test_empty_dataset_export():
    with tempfile.TemporaryDirectory() as tmp_dir:
        csv_path, meta_path = DatasetExporter.export_to_csv([], tmp_dir, filename_prefix="empty_export")
        assert os.path.exists(csv_path)
        assert os.path.exists(meta_path)
        summary = DataQualityReporter.generate_summary([])
        assert summary["total_records"] == 0


# ===========================================================================
# 6. PIPELINE ORCHESTRATOR & DEDUPLICATION
# ===========================================================================

def test_build_features_for_user_with_deduplication(db_session, test_user):
    now = datetime.utcnow()
    # Add 2 duplicate pings with identical location and timestamp
    p1 = LocationPing(lat=18.5204, lng=73.8567, timestamp=now, owner_id=test_user.id)
    p2 = LocationPing(lat=18.5204, lng=73.8567, timestamp=now, owner_id=test_user.id)
    p3 = LocationPing(lat=18.5250, lng=73.8600, timestamp=now + timedelta(seconds=30), owner_id=test_user.id)

    db_session.add_all([p1, p2, p3])
    db_session.commit()

    features = build_features_for_user(db_session, test_user, limit=10)
    # The duplicate ping p2 must be filtered out
    assert len(features) == 2
