"""
SafeHer+ Unit Tests: Explainable Risk Scoring Engine
------------------------------------------------------
Validates multi-signal fusion, anti-double-counting guarantees,
missing/stale data policies, boundary conditions, conflicting signals,
safety escalation rules, and explainability attributions.
"""

import math
from datetime import datetime, timedelta, timezone
import pytest

from explainable_risk_scorer import (
    ExplainableRiskScorer,
    RiskScoringConfig,
    RiskScoringInput,
    ExplainableRiskResult,
    ContributingFactor,
    DataQualityReport
)


@pytest.fixture
def default_scorer():
    return ExplainableRiskScorer()


# ---------------------------------------------------------------------------
# 1. Normal Conditions Test
# ---------------------------------------------------------------------------

def test_normal_daytime_routine(default_scorer):
    """Normal daylight commuting in a familiar area with typical motion."""
    inp = RiskScoringInput(
        hour_of_day=14,
        is_weekend=0,
        is_typical_hour_for_user=True,
        lat=18.5204,
        lng=73.8567,
        nearest_risk_zone_dist_m=1200.0,
        is_inside_risk_zone=False,
        dist_to_frequent_place_m=40.0,
        is_in_frequent_place=True,
        speed_mps=1.3,
        accel_mag=9.8,
        jerk=1.2,
        gyro_mag=0.7,
        step_freq=1.8,
        stationary_seconds=10.0,
        is_journey_active=False
    )
    result = default_scorer.score(inp)

    assert isinstance(result, ExplainableRiskResult)
    assert result.risk_level == "LOW"
    assert result.risk_score < 0.35
    assert result.is_anomaly is False
    assert result.should_escalate is False
    assert result.countdown_seconds is None
    assert result.sos_trigger_authorized is False
    assert result.data_quality.status == "COMPLETE"
    assert result.data_quality.confidence_score == 1.0

    # Verify mitigation presence
    assert any(f.factor_id == "familiar_place_mitigation" for f in result.contributing_factors)
    assert len(result.mitigating_factors) > 0


# ---------------------------------------------------------------------------
# 2. High-Risk Combination Tests (Physical Fall & Acute Distress)
# ---------------------------------------------------------------------------

def test_high_risk_fall_and_prolonged_stillness(default_scorer):
    """Acute physical fall signature: violent impact followed by immobility."""
    inp = RiskScoringInput(
        hour_of_day=23,
        lat=18.5204,
        lng=73.8567,
        nearest_risk_zone_dist_m=90.0,
        is_inside_risk_zone=True,
        dist_to_frequent_place_m=3500.0,
        is_in_frequent_place=False,
        speed_mps=0.0,
        accel_mag=29.0,
        jerk=23.0,
        gyro_mag=10.0,
        step_freq=0.0,
        stationary_seconds=45.0,
        is_journey_active=True,
        route_deviation_m=550.0
    )
    result = default_scorer.score(inp)

    assert result.risk_level == "CRITICAL"
    assert result.risk_score >= 0.85
    assert result.is_anomaly is True
    assert result.should_escalate is True
    assert result.countdown_seconds == 15
    # Crucial safety rule: model score alone never authorizes external SOS directly
    assert result.sos_trigger_authorized is False

    # Check that fall signature was identified in factors
    kin_factors = [f for f in result.contributing_factors if f.factor_id == "kinematic_anomaly"]
    assert len(kin_factors) == 1
    assert kin_factors[0].severity == "CRITICAL"
    assert "Fall/Impact Detected" in kin_factors[0].observed_value
    assert "fall signature" in result.summary_explanation.lower()


# ---------------------------------------------------------------------------
# 3. Conflicting Signals Tests
# ---------------------------------------------------------------------------

def test_conflicting_signals_safe_location_but_violent_struggle(default_scorer):
    """User is in a familiar home area, but telemetry reveals violent physical struggle."""
    inp = RiskScoringInput(
        hour_of_day=15,
        lat=18.5204,
        lng=73.8567,
        dist_to_frequent_place_m=30.0,
        is_in_frequent_place=True,
        is_inside_risk_zone=False,
        accel_mag=26.0,
        jerk=19.0,
        gyro_mag=9.5,
        stationary_seconds=5.0  # struggle motion without immobility
    )
    result = default_scorer.score(inp)

    # Physical danger should override the safe geographic location
    assert result.risk_level in ["HIGH", "CRITICAL"]
    assert result.risk_score >= 0.65
    assert result.raw_domain_scores["kinematic_score"] > 0.60
    # But location mitigation should still be documented honestly
    assert any(f.factor_id == "familiar_place_mitigation" for f in result.contributing_factors)


def test_conflicting_signals_risk_zone_but_safe_daylight_rest(default_scorer):
    """User is near a risk zone at 14:00, but is resting safely in a known coffee shop (frequent place)."""
    inp = RiskScoringInput(
        hour_of_day=14,
        is_typical_hour_for_user=True,
        lat=18.5204,
        lng=73.8567,
        nearest_risk_zone_dist_m=120.0,
        is_inside_risk_zone=True,
        dist_to_frequent_place_m=40.0,
        is_in_frequent_place=True,
        accel_mag=9.8,
        jerk=1.0,
        stationary_seconds=300.0,  # sitting/resting
        speed_mps=0.0
    )
    result = default_scorer.score(inp)

    # Risk should remain controlled (LOW or lower MEDIUM), not panic/high
    assert result.risk_level in ["LOW", "MEDIUM"]
    assert result.risk_score < 0.50
    assert result.should_escalate is False


# ---------------------------------------------------------------------------
# 4. Missing & Stale Data Policy Tests (Neutral Handling)
# ---------------------------------------------------------------------------

def test_missing_sensor_telemetry_neutral_policy(default_scorer):
    """Missing sensor data must NEVER be classified as evidence of danger."""
    inp = RiskScoringInput(
        hour_of_day=12,
        lat=18.5204,
        lng=73.8567,
        # Sensors completely omitted
        accel_mag=None,
        jerk=None,
        gyro_mag=None,
        step_freq=None
    )
    result = default_scorer.score(inp)

    assert result.risk_level == "LOW"
    assert result.risk_score < 0.35
    assert result.should_escalate is False
    assert result.data_quality.status in ["DEGRADED", "MINIMAL"]
    assert "motion_sensors" in result.data_quality.missing_fields
    assert result.data_quality.confidence_score < 1.0

    # Ensure kinematic score is 0.0, not elevated
    assert result.raw_domain_scores["kinematic_score"] == 0.0
    kin_factor = next(f for f in result.contributing_factors if f.factor_id == "kinematic_anomaly")
    assert kin_factor.direction == "NEUTRAL"
    assert "missing motion data is neutrally handled" in kin_factor.explanation.lower()


def test_missing_location_telemetry(default_scorer):
    """Missing GPS coordinates must be neutrally handled without assuming danger."""
    inp = RiskScoringInput(
        hour_of_day=12,
        lat=None,
        lng=None,
        accel_mag=9.8,
        jerk=1.2
    )
    result = default_scorer.score(inp)

    assert result.risk_level == "LOW"
    assert "location" in result.data_quality.missing_fields
    assert result.raw_domain_scores["location_score"] == 0.0
    loc_factor = next(f for f in result.contributing_factors if f.factor_id == "location_risk")
    assert loc_factor.direction == "NEUTRAL"


def test_stale_location_decay(default_scorer):
    """A GPS ping from 45 minutes ago should have its spatial certainty decayed."""
    now = datetime(2026, 10, 20, 14, 0, 0, tzinfo=timezone.utc)
    old_loc_time = now - timedelta(minutes=45)

    inp = RiskScoringInput(
        timestamp=now,
        hour_of_day=14,
        lat=18.5204,
        lng=73.8567,
        location_timestamp=old_loc_time,
        is_inside_risk_zone=True,
        risk_zone_score=0.80,
        accel_mag=9.8
    )
    result = default_scorer.score(inp, now=now)

    assert "location" in result.data_quality.stale_fields
    assert result.data_quality.status == "STALE"
    assert result.data_quality.confidence_score < 0.90
    # Location score decayed below original 0.80
    assert result.raw_domain_scores["location_score"] < 0.50


# ---------------------------------------------------------------------------
# 5. Boundary Threshold Tests
# ---------------------------------------------------------------------------

def test_boundary_thresholds():
    """Verify exact categorization around threshold boundaries."""
    config = RiskScoringConfig(
        low_threshold=0.35,
        medium_threshold=0.65,
        high_threshold=0.85
    )
    scorer = ExplainableRiskScorer(config=config)

    # 1. Low band (< 0.35)
    inp_low = RiskScoringInput(
        hour_of_day=12,
        is_typical_hour_for_user=True,
        lat=18.5204,
        lng=73.8567,
        is_in_frequent_place=True,
        accel_mag=9.8,
        jerk=1.0
    )
    res_low = scorer.score(inp_low)
    assert res_low.risk_level == "LOW"
    assert res_low.risk_score < 0.35

    # 2. Medium band (0.35 <= score < 0.65)
    inp_med = RiskScoringInput(
        hour_of_day=23,
        lat=18.5204,
        lng=73.8567,
        is_journey_active=True,
        route_deviation_m=280.0,
        accel_mag=9.8,
        jerk=1.2
    )
    res_med = scorer.score(inp_med)
    assert res_med.risk_level == "MEDIUM"
    assert 0.35 <= res_med.risk_score < 0.65

    # 3. High band (0.65 <= score < 0.85)
    inp_high = RiskScoringInput(
        hour_of_day=23,
        accel_mag=24.0,
        jerk=16.0,
        gyro_mag=8.5,
        stationary_seconds=4.0
    )
    res_high = scorer.score(inp_high)
    assert res_high.risk_level == "HIGH"
    assert 0.65 <= res_high.risk_score < 0.85

    # 4. Critical band (>= 0.85)
    inp_crit = RiskScoringInput(
        accel_mag=28.0,
        jerk=22.0,
        stationary_seconds=30.0
    )
    res_crit = scorer.score(inp_crit)
    assert res_crit.risk_level == "CRITICAL"
    assert res_crit.risk_score >= 0.85


# ---------------------------------------------------------------------------
# 6. Invalid & Out-of-Bounds Input Tests
# ---------------------------------------------------------------------------

def test_invalid_and_extreme_inputs(default_scorer):
    """Negative speeds, impossible lat/lng, and NaNs must not crash the engine."""
    inp = RiskScoringInput(
        lat=999.0,                # Out of bounds
        lng=-999.0,
        speed_mps=-50.0,          # Negative
        accel_mag=float("nan"),   # NaN
        jerk=float("inf"),        # Inf
        stationary_seconds=999999.0
    )
    result = default_scorer.score(inp)

    assert isinstance(result, ExplainableRiskResult)
    assert 0.0 <= result.risk_score <= 1.0
    assert result.risk_level in ["LOW", "MEDIUM", "HIGH", "CRITICAL"]
    assert any("out_of_bounds" in u for u in result.data_quality.unreliable_fields)


# ---------------------------------------------------------------------------
# 7. Anti-Double-Counting Guarantee Verification
# ---------------------------------------------------------------------------

def test_anti_double_counting_property():
    """
    Verifies that when ML anomaly and kinematic motion both signal high threat,
    they corroborate via dampened fusion rather than additive inflation.
    """
    scorer = ExplainableRiskScorer()

    # Case A: Kinematics alone is high (0.80), ML is neutral (0.15)
    inp_a = RiskScoringInput(
        accel_mag=25.0, jerk=18.0, gyro_mag=8.0,
        precomputed_ml_score=0.15
    )
    res_a = scorer.score(inp_a)

    # Case B: ML alone is high (0.80), Kinematics is neutral
    inp_b = RiskScoringInput(
        accel_mag=9.8, jerk=1.2,
        precomputed_ml_score=0.80
    )
    res_b = scorer.score(inp_b)

    # Case C: Both ML and Kinematics are high (0.80)
    inp_c = RiskScoringInput(
        accel_mag=25.0, jerk=18.0, gyro_mag=8.0,
        precomputed_ml_score=0.80
    )
    res_c = scorer.score(inp_c)

    # Anti-double counting assertion:
    # A naive additive model would give ~ Score(A) + Score(B).
    # Fused score must be bounded and strictly less than sum of independent scores.
    assert res_c.risk_score < (res_a.risk_score + res_b.risk_score)
    assert res_c.raw_domain_scores["physical_fused"] <= 1.0


# ---------------------------------------------------------------------------
# 8. Emergency Signal Override & Safety Policy Tests
# ---------------------------------------------------------------------------

def test_emergency_signal_manual_sos_override(default_scorer):
    """Explicit hardware SOS button trigger immediately overrides to CRITICAL with SOS authorization."""
    inp = RiskScoringInput(
        emergency_signal="manual_sos",
        lat=18.5204,
        lng=73.8567
    )
    result = default_scorer.score(inp)

    assert result.risk_score == 1.0
    assert result.risk_level == "CRITICAL"
    assert result.should_escalate is True
    assert result.sos_trigger_authorized is True
    assert any(f.factor_id == "emergency_signal_override" for f in result.contributing_factors)


def test_emergency_signal_voice_trigger_override(default_scorer):
    """Confirmed distress keyword ('help me', 'bachao') overrides immediately."""
    inp = RiskScoringInput(
        emergency_signal="voice_confirmed",
        lat=18.5204,
        lng=73.8567
    )
    result = default_scorer.score(inp)

    assert result.risk_score == 1.0
    assert result.risk_level == "CRITICAL"
    assert result.sos_trigger_authorized is True


def test_safety_policy_streak_requirement():
    """
    Verifies that high model score requires streak satisfaction before auto-SOS authorization
    even when auto_sos_authorized policy is enabled.
    """
    config = RiskScoringConfig(
        auto_sos_authorized=True,
        escalation_streak_required=2
    )
    scorer = ExplainableRiskScorer(config=config)

    # Streak = 1: Should recommend escalation countdown, but NOT authorize immediate SOS yet
    inp_1 = RiskScoringInput(
        accel_mag=28.0, jerk=22.0, stationary_seconds=40.0,
        consecutive_high_risk_count=1
    )
    res_1 = scorer.score(inp_1)
    assert res_1.should_escalate is True
    assert res_1.sos_trigger_authorized is False

    # Streak = 2: Now satisfies streak requirement
    inp_2 = RiskScoringInput(
        accel_mag=28.0, jerk=22.0, stationary_seconds=40.0,
        consecutive_high_risk_count=2
    )
    res_2 = scorer.score(inp_2)
    assert res_2.should_escalate is True
    assert res_2.sos_trigger_authorized is True


# ---------------------------------------------------------------------------
# 9. Serialization & Explanation Completeness
# ---------------------------------------------------------------------------

def test_result_structure_and_serialization(default_scorer):
    """Ensures that the output dictionary adheres strictly to JSON-serializable types."""
    inp = RiskScoringInput(
        hour_of_day=23,
        lat=18.5204,
        lng=73.8567,
        accel_mag=25.0,
        jerk=18.0,
        stationary_seconds=30.0,
        is_inside_risk_zone=True
    )
    res = default_scorer.score(inp)
    out_dict = res.to_dict()

    assert isinstance(out_dict, dict)
    assert "risk_score" in out_dict
    assert "risk_level" in out_dict
    assert "legacy_level" in out_dict
    assert "is_anomaly" in out_dict
    assert "should_escalate" in out_dict
    assert "data_quality" in out_dict
    assert "contributing_factors" in out_dict
    assert "summary_explanation" in out_dict
    assert len(out_dict["contributing_factors"]) > 0

    # Verify each factor has all required fields
    for f in out_dict["contributing_factors"]:
        assert "factor_id" in f
        assert "name" in f
        assert "observed_value" in f
        assert "baseline_value" in f
        assert "normalized_score" in f
        assert "weighted_influence" in f
        assert "direction" in f
        assert "severity" in f
        assert "explanation" in f
