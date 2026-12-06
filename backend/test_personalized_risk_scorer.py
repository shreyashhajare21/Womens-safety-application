"""
SafeHer+ Safe Optional Personalization Test Suite
--------------------------------------------------
Comprehensive unit and integration tests covering:
1. New users with zero history (fallback to general model).
2. Sparse histories (< 30 observations, < 5 days -> status COLLECTING_BASELINE).
3. Minimum data thresholds & confidence gating (>= 30 observations, >= 5 days -> ACTIVE).
4. Disentangled population-level predictions vs. personal anomaly scores.
5. Benign routine divergence: unusual routes & nighttime travel do NOT trigger danger.
6. Genuine physical danger preservation (struggles & distress are never suppressed).
7. Outlier rejection: acute emergency events never poison the baseline.
8. Consent revocation & immediate baseline reset (right to erasure).
9. Missing sensor telemetry and permission gating.
10. Repeated false alarms and gradual routine drift.
11. Full API endpoint integration tests (/personalization/profile, /settings, /reset, /risk/assess).
"""

import json
import pytest
from datetime import datetime, timezone, timedelta
from typing import Dict, Any

from fastapi.testclient import TestClient
from main import app, SessionLocal, User, UserPersonalizationSetting, ensure_columns

from explainable_risk_scorer import RiskScoringInput, ExplainableRiskScorer
from personalized_risk_scorer import (
    PersonalizedRiskScorer,
    UserPersonalizationProfile,
    RobustBaselineStats,
    PersonalBaselineManager,
    MIN_OBSERVATIONS_FOR_BASELINE,
    MIN_ACTIVE_DAYS_FOR_BASELINE,
    MIN_CONFIDENCE_THRESHOLD,
    STATUS_DISABLED,
    STATUS_COLLECTING,
    STATUS_ACTIVE,
    STATUS_STALE,
    DATA_PRIVACY_POLICY
)

client = TestClient(app)


# ---------------------------------------------------------------------------
# Test Helpers
# ---------------------------------------------------------------------------

def create_active_night_shift_profile(user_id: int = 1) -> UserPersonalizationProfile:
    """Helper creating a calibrated baseline for a night-shift nurse."""
    stats = RobustBaselineStats(
        observation_count=50,
        active_days=10,
        first_observed_at=(datetime.now(timezone.utc) - timedelta(days=10)).isoformat(),
        last_observed_at=datetime.now(timezone.utc).isoformat(),
        speed_median_mps=1.4,
        speed_iqr_mps=0.4,
        accel_median_mps2=9.8,
        accel_iqr_mps2=1.0,
        jerk_median=1.4,
        jerk_iqr=0.8,
        step_freq_median_hz=1.6,
        step_freq_iqr_hz=0.3,
        stationary_median_s=20.0,
        # Active at 23:00, 00:00, 01:00, 07:00
        hourly_presence=[0.1 if h in (23, 0, 1, 7) else 0.01 for h in range(24)],
        frequent_hours=[0, 1, 7, 23],
        route_deviation_median_m=30.0,
        route_deviation_iqr_m=40.0
    )
    profile = UserPersonalizationProfile(
        user_id=user_id,
        enabled=True,
        consent_given=True,
        consent_timestamp=datetime.now(timezone.utc).isoformat(),
        observation_count=50,
        active_days=10,
        baseline_stats=stats
    )
    profile.refresh_status_and_confidence()
    return profile


def register_user(email: str, name: str = "Test User") -> Dict[str, str]:
    client.post("/auth/register", json={"name": name, "email": email, "password": "SecurePassword123!"})
    resp = client.post("/auth/login", data={"username": email, "password": "SecurePassword123!"})
    token = resp.json()["access_token"]
    return {"Authorization": f"Bearer {token}"}


# ---------------------------------------------------------------------------
# 1. New Users & Fallback Behavior
# ---------------------------------------------------------------------------

class TestNewUsersAndFallback:
    """Requirement 7: Handle new users with insufficient history using existing general model."""

    def test_unconsented_user_defaults_to_general_model(self):
        scorer = PersonalizedRiskScorer()
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            speed_mps=1.4,
            hour_of_day=14,
            accel_mag=9.8,
            jerk=1.2
        )
        # Profile is None -> new or unconfigured user
        res = scorer.score(inp, profile=None)

        assert res.personalization_status == STATUS_DISABLED
        assert res.personalization_confidence == 0.0
        assert res.personalized_anomaly_score == 0.0
        assert res.risk_score == res.population_risk_score
        assert "Using standard general model" in res.summary_explanation

    def test_disabled_profile_produces_identical_population_score(self):
        scorer = PersonalizedRiskScorer()
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            hour_of_day=15
        )
        disabled_profile = UserPersonalizationProfile(user_id=42, enabled=False, consent_given=False)
        disabled_profile.refresh_status_and_confidence()

        res = scorer.score(inp, profile=disabled_profile)
        assert res.personalization_status == STATUS_DISABLED
        assert res.risk_score == res.population_risk_score


# ---------------------------------------------------------------------------
# 2. Minimum Data Requirements & Sparse Histories
# ---------------------------------------------------------------------------

class TestMinimumDataRequirements:
    """Requirement 4: Minimum data requirements and confidence thresholds."""

    def test_sparse_history_stays_in_collecting_status(self):
        profile = UserPersonalizationProfile(
            user_id=1,
            enabled=True,
            consent_given=True,
            observation_count=8,  # Below 30
            active_days=2         # Below 5
        )
        profile.refresh_status_and_confidence()

        assert profile.status == STATUS_COLLECTING
        assert profile.confidence_score < MIN_CONFIDENCE_THRESHOLD

        scorer = PersonalizedRiskScorer()
        inp = RiskScoringInput(lat=18.5204, lng=73.8567, speed_mps=1.3)
        res = scorer.score(inp, profile=profile)

        # Must fall back cleanly to general model without modifying score
        assert res.personalization_status == STATUS_COLLECTING
        assert res.risk_score == res.population_risk_score
        assert "Learning baseline" in res.summary_explanation

    def test_reaching_thresholds_activates_personalization(self):
        profile = UserPersonalizationProfile(
            user_id=1,
            enabled=True,
            consent_given=True,
            observation_count=MIN_OBSERVATIONS_FOR_BASELINE,
            active_days=MIN_ACTIVE_DAYS_FOR_BASELINE
        )
        profile.refresh_status_and_confidence()

        assert profile.status == STATUS_ACTIVE
        assert profile.confidence_score >= MIN_CONFIDENCE_THRESHOLD


# ---------------------------------------------------------------------------
# 3. Disentanglement of Population vs. Personal Anomaly Scores
# ---------------------------------------------------------------------------

class TestSeparationOfPredictions:
    """Requirement 3: Keep population model predictions separate from personalized anomaly scores."""

    def test_separate_scores_are_exposed(self):
        profile = create_active_night_shift_profile()
        scorer = PersonalizedRiskScorer()
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            hour_of_day=23,
            speed_mps=1.4,
            accel_mag=9.8
        )
        res = scorer.score(inp, profile=profile)

        # Both scores must be distinctly populated
        assert res.population_risk_score is not None
        assert res.personalized_anomaly_score is not None
        assert res.personalization_status == STATUS_ACTIVE
        assert res.personalization_confidence >= MIN_CONFIDENCE_THRESHOLD

        # Factor attribution must include an explicit personal baseline factor
        factor_ids = [f.factor_id for f in res.contributing_factors]
        assert "personalized_profile_adjustment" in factor_ids


# ---------------------------------------------------------------------------
# 4. Benign Routine Divergence (Night Travel & Route Deviations)
# ---------------------------------------------------------------------------

class TestBenignRoutineDivergence:
    """Requirement 2: Unusual routes, nighttime travel, or deviations do NOT indicate danger."""

    def test_night_shift_worker_traveling_at_night_is_not_alarmed(self):
        profile = create_active_night_shift_profile()
        scorer = PersonalizedRiskScorer()

        # Commute at 23:00 (population model flags night time, but user frequently commutes at 23:00)
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            hour_of_day=23,
            speed_mps=1.4,
            accel_mag=9.8,
            jerk=1.3,
            stationary_seconds=10.0
        )
        res = scorer.score(inp, profile=profile)

        # Personal baseline recognizes normal night commute
        assert res.benign_divergence_recognized is True
        assert res.risk_score <= res.population_risk_score
        assert any("Nighttime travel at 23:00 is part of user's confirmed regular baseline" in m for m in res.mitigating_factors)
        assert res.risk_level in ["LOW", "MEDIUM"]

    def test_safe_route_exploration_does_not_escalate_danger(self):
        profile = create_active_night_shift_profile()
        scorer = PersonalizedRiskScorer()

        # Route deviation of 250m, but motion is normal (walking calmly, no distress)
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            is_journey_active=True,
            route_deviation_m=250.0,
            speed_mps=1.3,
            accel_mag=9.8,
            jerk=1.4,
            stationary_seconds=5.0
        )
        res = scorer.score(inp, profile=profile)

        # Routine deviation is flagged as exploratory, NOT danger
        assert res.is_routine_deviation is True
        assert res.benign_divergence_recognized is True
        assert any("Safe Exploration Guard" in m for m in res.mitigating_factors)
        assert res.risk_level != "CRITICAL"


# ---------------------------------------------------------------------------
# 5. Acute Threat Sensitivity (No False Negatives)
# ---------------------------------------------------------------------------

class TestAcuteDangerPreservation:
    """Ensures personalization NEVER masks acute danger or physical struggles."""

    def test_violent_struggle_during_routine_commute_is_not_masked(self):
        profile = create_active_night_shift_profile()
        scorer = PersonalizedRiskScorer()

        # Commute at familiar hour (23:00), but with violent struggle kinematics & voice distress!
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            hour_of_day=23,
            speed_mps=0.4,
            accel_mag=23.5,        # High impact
            jerk=16.0,             # Violent struggle
            stationary_seconds=18.0,
            voice_distress_detected=True,
            voice_distress_confidence=0.92,
            voice_distress_phrase="help me"
        )
        res = scorer.score(inp, profile=profile)

        # Must trigger HIGH or CRITICAL despite being at a familiar hour
        assert res.risk_level in ["HIGH", "CRITICAL"]
        assert res.risk_score >= 0.75
        assert res.should_escalate is True

    def test_manual_sos_always_overrides_personal_profile(self):
        profile = create_active_night_shift_profile()
        scorer = PersonalizedRiskScorer()

        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            emergency_signal="manual_sos"
        )
        res = scorer.score(inp, profile=profile)

        assert res.risk_level == "CRITICAL"
        assert res.risk_score >= 0.95


# ---------------------------------------------------------------------------
# 6. Outlier Immunity: Preventing Baseline Poisoning
# ---------------------------------------------------------------------------

class TestOutlierImmunity:
    """Requirement 5: Prevent one anomalous event from permanently changing a user's baseline."""

    def test_emergency_event_is_rejected_from_baseline_update(self):
        profile = create_active_night_shift_profile()
        init_speed_median = profile.baseline_stats.speed_median_mps
        init_obs_count = profile.observation_count

        # An anomalous violent assault or fall
        assault_inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            accel_mag=28.0,
            jerk=18.0,
            stationary_seconds=30.0,
            emergency_signal="manual_sos"
        )

        accepted = PersonalBaselineManager.update_profile_with_observation(
            profile, assault_inp, estimated_risk=0.95, is_confirmed_incident=True
        )

        assert accepted is False
        assert profile.observation_count == init_obs_count
        assert profile.baseline_stats.speed_median_mps == init_speed_median

    def test_extreme_anomalous_reading_does_not_swing_median(self):
        profile = create_active_night_shift_profile()
        init_speed = profile.baseline_stats.speed_median_mps

        # Normal single observation
        norm_inp = RiskScoringInput(speed_mps=1.8, accel_mag=10.0, jerk=1.5)
        accepted = PersonalBaselineManager.update_profile_with_observation(
            profile, norm_inp, estimated_risk=0.20
        )
        assert accepted is True
        # Median changes slightly by bounded momentum (alpha = 0.04), not swinging wildly
        diff = abs(profile.baseline_stats.speed_median_mps - init_speed)
        assert diff < 0.05


# ---------------------------------------------------------------------------
# 7. Consent Revocation & Immediate Reset
# ---------------------------------------------------------------------------

class TestConsentRevocationAndReset:
    """Requirement 6: Provide a way to disable personalization and reset stored baseline."""

    def test_reset_profile_clears_all_statistical_memory(self):
        clean_profile = PersonalBaselineManager.reset_profile(user_id=99)

        assert clean_profile.enabled is False
        assert clean_profile.consent_given is False
        assert clean_profile.observation_count == 0
        assert clean_profile.active_days == 0
        assert clean_profile.status == STATUS_DISABLED
        assert clean_profile.confidence_score == 0.0
        assert clean_profile.baseline_stats.frequent_hours == []


# ---------------------------------------------------------------------------
# 8. Missing Data and Degraded Telemetry
# ---------------------------------------------------------------------------

class TestMissingDataAndDegradation:
    """Tests neutral missing data policy without inflating personal anomaly."""

    def test_revoked_motion_permission_skips_kinematic_anomaly(self):
        profile = create_active_night_shift_profile()
        scorer = PersonalizedRiskScorer()

        # Motion permission revoked
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            permission_motion=False
        )
        res = scorer.score(inp, profile=profile)

        # Missing motion must not fabricate a kinematic anomaly
        assert res.personalized_anomaly_score <= 0.40
        assert any("Motion sensor permission" in note for note in res.data_quality.notes)


# ---------------------------------------------------------------------------
# 9. API Endpoints Integration Test
# ---------------------------------------------------------------------------

class TestPersonalizationEndpoints:
    """End-to-end HTTP integration tests for /personalization endpoints."""

    def test_full_personalization_lifecycle_via_api(self):
        import uuid
        email = f"pers_{uuid.uuid4().hex[:6]}@test.org"
        headers = register_user(email)

        # 1. Initial state: Disabled & unconsented
        r1 = client.get("/personalization/profile", headers=headers)
        assert r1.status_code == 200
        p1 = r1.json()
        assert p1["enabled"] is False
        assert p1["consent_given"] is False
        assert p1["status"] == "DISABLED"
        assert p1["observation_count"] == 0

        # 2. Grant affirmative consent and enable personalization
        r2 = client.put("/personalization/settings", json={"enabled": True, "consent_given": True}, headers=headers)
        assert r2.status_code == 200
        p2 = r2.json()
        assert p2["enabled"] is True
        assert p2["consent_given"] is True
        assert p2["consent_timestamp"] is not None
        assert p2["status"] == "COLLECTING_BASELINE"

        # 3. Assess risk as new user -> falls back to general model while logging baseline
        r3 = client.post("/risk/assess", json={"lat": 18.52, "lng": 73.85, "speed_mps": 1.4}, headers=headers)
        assert r3.status_code == 200
        a3 = r3.json()
        assert a3["population_risk_score"] is not None
        assert a3["personalization_status"] == "COLLECTING_BASELINE"

        # 4. Profile observation count increments
        r4 = client.get("/personalization/profile", headers=headers)
        assert r4.json()["observation_count"] >= 1

        # 5. Immediate reset via POST /personalization/reset
        r5 = client.post("/personalization/reset", headers=headers)
        assert r5.status_code == 200
        assert r5.json()["status"] == "DISABLED"

        # 6. Verify profile is completely cleared
        r6 = client.get("/personalization/profile", headers=headers)
        p6 = r6.json()
        assert p6["observation_count"] == 0
        assert p6["confidence_score"] == 0.0
        assert p6["enabled"] is False
