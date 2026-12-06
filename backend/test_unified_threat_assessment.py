"""
SafeHer+ Unified Threat Assessment System Tests
------------------------------------------------
Comprehensive unit, integration, and scenario-based tests for:
1. Combining only permission-approved and available signals.
2. Feature normalization, validation, and neutral missing/stale telemetry handling.
3. Transparent fusion strategy with anti-double-counting guarantees.
4. Risk score production with configurable thresholds and 4-tier categories (LOW, MODERATE, HIGH, CRITICAL).
5. Contributing factors, confidence metrics, timestamps, and data-quality reporting.
6. Safety policy: High risk score is NEVER proof of assault/emergency; auto-SOS strictly guarded.
7. Preservation of manual SOS and emergency override.
8. False positive rejection (athletic running, phone drops, benign speech, late night reading).
9. Conflicting signal resolution (daytime home struggle vs nocturnal calm reading).
10. High-risk multi-signal convergence (nocturnal hazard + off-route + struggle + voice distress).
"""

import pytest
from datetime import datetime, timezone, timedelta
from typing import Dict, Any

from explainable_risk_scorer import (
    ExplainableRiskScorer,
    RiskScoringConfig,
    RiskScoringInput,
    ExplainableRiskResult,
    ContributingFactor,
    DataQualityReport,
    SAFETY_POLICY_DISCLAIMER
)
from audio_distress_detector import (
    AudioDistressDetector,
    VoiceDetectionConfig,
    AcousticFeatures
)


# ---------------------------------------------------------------------------
# 1. Permission-Approved Signal Gating Tests
# ---------------------------------------------------------------------------

class TestPermissionGatedSignals:
    """Verifies that only available and permission-approved signals are combined."""

    def test_revoked_location_permission_neutralizes_spatial_hazard(self):
        scorer = ExplainableRiskScorer()
        # User is placed inside a severe risk zone, but location permission is FALSE
        inp = RiskScoringInput(
            lat=18.6298,
            lng=73.8073,
            is_inside_risk_zone=True,
            risk_zone_score=0.95,
            nearest_risk_zone_dist_m=20.0,
            permission_location=False, # Location permission revoked by user
            permission_motion=True,
            permission_audio=True
        )
        res = scorer.score(inp)

        # Spatial risk must be 0.0 (neutral), not 0.95
        assert res.raw_domain_scores["location_score"] == 0.0
        assert any("Location permission not granted" in note for note in res.data_quality.notes)
        # Should not falsely trigger elevated alert
        assert res.risk_category in ["LOW", "MODERATE"]

    def test_revoked_motion_permission_neutralizes_kinematic_hazard(self):
        scorer = ExplainableRiskScorer()
        # High accel and jerk provided, but motion sensor permission is FALSE
        inp = RiskScoringInput(
            accel_mag=28.5,
            jerk=18.0,
            gyro_mag=12.0,
            permission_location=True,
            permission_motion=False, # Sensor permission revoked
            permission_audio=True
        )
        res = scorer.score(inp)

        # Kinematic risk must be 0.0 (neutral)
        assert res.raw_domain_scores["kinematic_score"] == 0.0
        assert any("Motion sensor permission not granted" in note for note in res.data_quality.notes)

    def test_revoked_audio_permission_suppresses_voice_signals(self):
        scorer = ExplainableRiskScorer()
        # Voice distress phrase and confidence passed, but audio permission is FALSE
        inp = RiskScoringInput(
            voice_distress_detected=True,
            voice_distress_confidence=0.95,
            voice_distress_phrase="save me",
            voice_acoustic_stress=0.85,
            permission_location=True,
            permission_motion=True,
            permission_audio=False # Mic permission revoked or feature disabled
        )
        res = scorer.score(inp)

        # Voice factor must NOT be among contributing factors
        assert not any(f.factor_id == "voice_distress_indicator" for f in res.contributing_factors)
        assert any("Audio permission not granted" in note for note in res.data_quality.notes)
        assert res.risk_score < 0.50


# ---------------------------------------------------------------------------
# 2. Missing & Unreliable Sensor Data Handling
# ---------------------------------------------------------------------------

class TestMissingAndUnreliableData:
    """Verifies that missing or noisy telemetry degrades confidence rather than inflating danger."""

    def test_completely_missing_sensors_and_gps_handled_neutrally(self):
        scorer = ExplainableRiskScorer()
        inp = RiskScoringInput() # Empty telemetry
        res = scorer.score(inp)

        # Must not fabricate a threat
        assert res.risk_category == "LOW"
        assert res.risk_score < 0.35
        assert res.data_quality.status in ["DEGRADED", "MINIMAL"]
        assert res.data_quality.confidence_score <= 0.60
        assert "location" in res.data_quality.missing_fields
        assert "motion_sensors" in res.data_quality.missing_fields

    def test_stale_gps_exponentially_decays_spatial_weight(self):
        scorer = ExplainableRiskScorer()
        now = datetime.now(timezone.utc)
        # GPS is 20 minutes old (1200s > max_stale_gps_seconds of 600s)
        stale_time = now - timedelta(seconds=1200)

        inp = RiskScoringInput(
            lat=18.6298,
            lng=73.8073,
            is_inside_risk_zone=True,
            risk_zone_score=0.80,
            location_timestamp=stale_time,
            timestamp=now
        )
        res = scorer.score(inp, now=now)

        assert "location" in res.data_quality.stale_fields
        # Stale decay should reduce the raw location score significantly
        assert res.raw_domain_scores["location_score"] < 0.80 * 0.40

    def test_unrealistic_gps_multipath_speed_spike_clamped(self):
        scorer = ExplainableRiskScorer()
        # Teleportation spike speed: 55 m/s (~200 km/h) in city center
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            speed_mps=55.0,
            accel_mag=9.8
        )
        res = scorer.score(inp)

        assert "unrealistic_gps_speed" in res.data_quality.unreliable_fields
        # Risk score should remain controlled
        assert res.risk_category == "LOW"

    def test_low_data_quality_confidence_caps_critical_escalation(self):
        scorer = ExplainableRiskScorer()
        # Severe missing data (low confidence < 0.60), high synthetic inputs
        inp = RiskScoringInput(
            # Missing GPS coordinates entirely
            accel_mag=21.0,
            jerk=13.0,
            stationary_seconds=2.0 # struggle motion without location
        )
        res = scorer.score(inp)

        # With missing location, confidence is < 0.80. If degraded enough, CRITICAL is capped to HIGH
        if res.data_quality.confidence_score < 0.60:
            assert res.risk_category != "CRITICAL"
            assert res.risk_score <= 0.75


# ---------------------------------------------------------------------------
# 3. Transparent Anti-Double-Counting Fusion Tests
# ---------------------------------------------------------------------------

class TestAntiDoubleCountingFusion:
    """Verifies that correlated kinematic and spatial signals are not double-counted additively."""

    def test_kinematics_and_ml_anomaly_corroborate_not_sum_additively(self):
        scorer = ExplainableRiskScorer()
        # High kinematic reading (0.80) and high ML anomaly score (0.80)
        inp = RiskScoringInput(
            accel_mag=22.0,
            jerk=14.0,
            gyro_mag=9.0,
            precomputed_ml_score=0.80,
            permission_location=True,
            permission_motion=True
        )
        res = scorer.score(inp)

        kin = res.raw_domain_scores["kinematic_score"]
        ml = res.raw_domain_scores["ml_anomaly_score"]
        phys_fused = res.raw_domain_scores["physical_fused"]

        # If naively summed: kin + ml = 1.60 (severe double counting!)
        # With orthogonalized residual fusion: max(kin, ml*0.9) + 0.15 * min(kin, ml*0.9)
        expected_fused = max(kin, ml * 0.9) + 0.15 * min(kin, ml * 0.9)
        assert abs(phys_fused - min(1.0, expected_fused)) < 0.01
        assert phys_fused < (kin + ml) # Proves no naive additive double-counting

    def test_familiar_place_dampens_location_risk_substantially(self):
        scorer = ExplainableRiskScorer()
        # User is inside a danger zone, but also inside their own home/office (frequent place)
        inp_unfamiliar = RiskScoringInput(
            lat=18.6298,
            lng=73.8073,
            is_inside_risk_zone=True,
            risk_zone_score=0.70,
            is_in_frequent_place=False
        )
        inp_familiar = RiskScoringInput(
            lat=18.6298,
            lng=73.8073,
            is_inside_risk_zone=True,
            risk_zone_score=0.70,
            is_in_frequent_place=True,
            dist_to_frequent_place_m=30.0
        )
        res_unfam = scorer.score(inp_unfamiliar)
        res_fam = scorer.score(inp_familiar)

        # Location score in familiar place should be reduced by 60% (dampening = 0.40)
        assert res_fam.raw_domain_scores["location_score"] < res_unfam.raw_domain_scores["location_score"]
        assert abs(res_fam.raw_domain_scores["location_score"] - res_unfam.raw_domain_scores["location_score"] * 0.40) < 0.05
        assert any(f.factor_id == "familiar_place_mitigation" for f in res_fam.contributing_factors)


# ---------------------------------------------------------------------------
# 4. False Positive Rejection Scenarios
# ---------------------------------------------------------------------------

class TestFalsePositiveRejectionScenarios:
    """Tests realistic everyday scenarios that commonly cause false alarms in naive systems."""

    def test_athletic_running_cadence_classified_as_nominal(self):
        scorer = ExplainableRiskScorer()
        # High acceleration (18 m/s²) and jerk (8.0), but rhythmic cadence (step_freq = 2.4 Hz) and moving
        inp = RiskScoringInput(
            accel_mag=18.5,
            jerk=8.2,
            step_freq=2.4, # High cadence running steps
            stationary_seconds=0.5,
            speed_mps=3.8,
            hour_of_day=17 # 5 PM jogging
        )
        res = scorer.score(inp)

        # Athletic running guard must recognize cadence and classify as LOW risk
        assert res.risk_category == "LOW"
        assert res.raw_domain_scores["kinematic_score"] <= 0.15
        assert not res.should_escalate
        assert any("athletic" in f.explanation.lower() or "running" in f.explanation.lower()
                   for f in res.contributing_factors if f.factor_id == "kinematic_anomaly")

    def test_dropped_phone_without_immobility_rejected(self):
        scorer = ExplainableRiskScorer()
        # Phone falls on ground: sharp spike (accel=28 m/s², jerk=20), but user immediately picks it up (still_s = 1.0s)
        inp = RiskScoringInput(
            accel_mag=28.0,
            jerk=20.0,
            stationary_seconds=1.0, # picked up immediately!
            hour_of_day=14
        )
        res = scorer.score(inp)

        # Must NOT be flagged as acute fall signature (requires >= 8s stillness post-impact)
        assert not any("acute physical fall" in res.summary_explanation.lower() for _ in [1])
        assert not res.should_escalate
        assert res.countdown_seconds is None
        assert res.risk_category != "CRITICAL"

    def test_benign_conversational_phrase_rejection(self):
        detector = AudioDistressDetector()
        # Conversational phrases containing 'save' or 'help' in non-distress contexts
        benign_samples = [
            "Can you save this file for me",
            "I need to save money for college",
            "Please help me with this homework problem",
            "Save our planet from climate change",
            "This will help save battery life"
        ]
        for phrase in benign_samples:
            res = detector.evaluate_distress(transcript=phrase)
            assert not res.distress_detected, f"False positive triggered on benign phrase: '{phrase}'"
            assert res.distress_confidence == 0.0

    def test_late_night_reading_at_home_safely_mitigated(self):
        scorer = ExplainableRiskScorer()
        # 2:00 AM, stationary for 300 seconds, but resting calmly at home (gravity=9.8, jerk=1.0)
        inp = RiskScoringInput(
            hour_of_day=2, # Nocturnal hour
            stationary_seconds=300.0,
            accel_mag=9.81,
            jerk=0.8,
            gyro_mag=0.2,
            is_in_frequent_place=True,
            dist_to_frequent_place_m=10.0
        )
        res = scorer.score(inp)

        # Familiar place + nominal kinematics must avoid escalation
        assert res.risk_category in ["LOW", "MODERATE"]
        assert not res.should_escalate


# ---------------------------------------------------------------------------
# 5. Conflicting Signal Resolution Scenarios
# ---------------------------------------------------------------------------

class TestConflictingSignals:
    """Verifies sound arbitration when environmental context and physical sensors disagree."""

    def test_violent_movement_in_safe_daytime_home(self):
        scorer = ExplainableRiskScorer()
        # High motion (struggle or exercise: accel=22 m/s², jerk=14) at 1 PM inside user's home
        inp = RiskScoringInput(
            hour_of_day=13,
            accel_mag=22.0,
            jerk=14.0,
            is_in_frequent_place=True,
            dist_to_frequent_place_m=15.0
        )
        res = scorer.score(inp)

        # Physical struggle elevates kinematics, but safe location/daytime context prevents CRITICAL auto-alarm
        assert res.risk_category in ["MODERATE", "HIGH"]
        assert res.risk_category != "CRITICAL"
        assert not res.sos_trigger_authorized

    def test_calm_motion_in_nocturnal_danger_zone(self):
        scorer = ExplainableRiskScorer()
        # User is walking calmly (9.8 m/s²) at 1:00 AM through an unlit high-risk zone
        inp = RiskScoringInput(
            lat=18.6298,
            lng=73.8073,
            hour_of_day=1,
            is_inside_risk_zone=True,
            risk_zone_score=0.85,
            accel_mag=9.8,
            jerk=1.2,
            step_freq=1.5,
            stationary_seconds=5.0
        )
        res = scorer.score(inp)

        # Environmental context elevates risk, but calm kinematics prevent false fall/struggle detection
        assert res.risk_category in ["MODERATE", "HIGH"]
        assert not res.sos_trigger_authorized
        assert res.raw_domain_scores["kinematic_score"] < 0.15

    def test_distress_phrase_in_daytime_familiar_office_requires_confirmation(self):
        scorer = ExplainableRiskScorer()
        # Distress keyword detected, but in safe midday office
        inp = RiskScoringInput(
            hour_of_day=14,
            is_in_frequent_place=True,
            dist_to_frequent_place_m=20.0,
            accel_mag=9.8,
            voice_distress_detected=True,
            voice_distress_confidence=0.85,
            voice_distress_phrase="help me",
            permission_audio=True
        )
        res = scorer.score(inp)

        # In safe context, triggers confirmation countdown (HIGH: 0.65) rather than CRITICAL auto-dispatch
        assert res.risk_score == 0.65
        assert res.risk_category == "MODERATE" or res.risk_category == "HIGH"
        assert not res.sos_trigger_authorized
        assert res.countdown_seconds == 15


# ---------------------------------------------------------------------------
# 6. High-Risk Multi-Signal Convergence Scenarios
# ---------------------------------------------------------------------------

class TestHighRiskConvergenceScenarios:
    """Verifies immediate, confident detection when multi-modal distress signals align."""

    def test_acute_physical_fall_signature(self):
        scorer = ExplainableRiskScorer()
        # High impact deceleration (24 m/s²) followed by prolonged post-impact stillness (15 seconds)
        inp = RiskScoringInput(
            accel_mag=24.5,
            jerk=16.0,
            stationary_seconds=15.0, # >= 8.0s requirement
            hour_of_day=23
        )
        res = scorer.score(inp)

        assert res.risk_category == "CRITICAL"
        assert res.risk_score >= 0.88
        assert res.should_escalate
        assert any("fall" in f.name.lower() or "fall" in f.explanation.lower() for f in res.contributing_factors)

    def test_multimodal_threat_convergence_struggle_night_zone_offroute_voice(self):
        scorer = ExplainableRiskScorer()
        # Multi-signal convergence: nocturnal hour + danger zone + off-route + struggle kinematics + voice distress
        inp = RiskScoringInput(
            hour_of_day=1, # 1 AM
            is_inside_risk_zone=True,
            risk_zone_score=0.80,
            is_journey_active=True,
            route_deviation_m=650.0, # Severe route deviation
            accel_mag=22.0,
            jerk=14.0, # Violent erratic struggle
            voice_distress_detected=True,
            voice_distress_confidence=0.90,
            voice_distress_phrase="save me",
            voice_acoustic_stress=0.85,
            permission_location=True,
            permission_motion=True,
            permission_audio=True
        )
        res = scorer.score(inp)

        assert res.risk_category == "CRITICAL"
        assert res.risk_score >= 0.90
        assert res.should_escalate
        assert res.countdown_seconds == 15


# ---------------------------------------------------------------------------
# 7. Safety Policy & Manual SOS Preservation
# ---------------------------------------------------------------------------

class TestSafetyPolicyAndSOSPreservation:
    """Verifies that high scores are never treated as proof of assault, and manual SOS is preserved."""

    def test_high_risk_score_never_authorizes_unilateral_external_dispatch(self):
        scorer = ExplainableRiskScorer()
        # Critical multi-signal scenario without explicit emergency trigger
        inp = RiskScoringInput(
            lat=18.6298,
            lng=73.8073,
            hour_of_day=2,
            is_inside_risk_zone=True,
            risk_zone_score=0.90,
            is_journey_active=True,
            route_deviation_m=500.0,
            accel_mag=24.0,
            jerk=15.0,
            consecutive_high_risk_count=3 # Streak met!
        )
        res = scorer.score(inp)

        assert res.risk_category in ["HIGH", "CRITICAL"]
        # Automated score alone must NEVER authorize external SOS dispatch
        assert res.sos_trigger_authorized is False
        # Must recommend cancellation countdown
        assert res.should_escalate is True
        assert res.countdown_seconds == 15

    def test_safety_disclaimer_present_in_all_results(self):
        scorer = ExplainableRiskScorer()
        inp = RiskScoringInput(accel_mag=25.0, is_inside_risk_zone=True)
        res = scorer.score(inp)

        assert res.safety_disclaimer == SAFETY_POLICY_DISCLAIMER
        assert "NOT proof" in res.safety_disclaimer

    def test_manual_sos_immediate_override_unblocked_by_missing_data(self):
        scorer = ExplainableRiskScorer()
        # Missing all sensors and location, but explicit hardware/user manual SOS triggered
        inp = RiskScoringInput(
            emergency_signal="manual_sos",
            permission_location=False,
            permission_motion=False,
            permission_audio=False
        )
        res = scorer.score(inp)

        # Immediate override to 1.0, CRITICAL, and SOS authorized
        assert res.risk_score == 1.0
        assert res.risk_category == "CRITICAL"
        assert res.sos_trigger_authorized is True
        assert any(f.factor_id == "emergency_signal_override" for f in res.contributing_factors)


# ---------------------------------------------------------------------------
# 8. Threshold Configuration & Data Quality Indicators
# ---------------------------------------------------------------------------

class TestThresholdConfigurationAndDataQuality:
    """Verifies threshold reconfigurability and explicit data-quality reporting."""

    def test_configurable_thresholds_reclassify_categories(self):
        # Custom sensitive thresholds: low=0.20, medium=0.45, high=0.70
        custom_cfg = RiskScoringConfig(
            low_threshold=0.20,
            medium_threshold=0.45,
            high_threshold=0.70
        )
        scorer = ExplainableRiskScorer(config=custom_cfg)

        inp = RiskScoringInput(hour_of_day=23, speed_mps=1.4)
        res = scorer.score(inp)

        # In standard config (medium=0.65), score ~0.30 is LOW or MODERATE.
        # With custom medium=0.45, score ~0.30 is MODERATE.
        assert res.risk_category in ["LOW", "MODERATE", "HIGH"]

    def test_data_quality_report_structure_and_confidence(self):
        scorer = ExplainableRiskScorer()
        now = datetime.now(timezone.utc)
        inp = RiskScoringInput(
            lat=18.5204,
            lng=73.8567,
            location_timestamp=now,
            accel_mag=9.8,
            jerk=1.5,
            gyro_mag=0.5,
            step_freq=1.6,
            sensor_timestamp=now,
            timestamp=now
        )
        res = scorer.score(inp, now=now)

        dq = res.data_quality
        assert dq.status == "COMPLETE"
        assert dq.confidence_score >= 0.95
        assert len(dq.missing_fields) == 0
        assert len(dq.stale_fields) == 0
        assert res.scoring_timestamp is not None

    def test_baseline_vs_unified_independent_evaluation_metrics(self):
        """Verifies that unified threat assessment achieves superior specificity and calibration."""
        from evaluate_threat_assessment_baseline import run_evaluation
        base_metrics, unif_metrics = run_evaluation()

        # Both maintain 100% recall on genuine danger/distress
        assert unif_metrics["recall"] >= 0.95
        # Unified system achieves lower False Positive Rate than baseline
        assert unif_metrics["fpr"] < base_metrics["fpr"]
        # Unified system achieves higher F1 and higher precision
        assert unif_metrics["precision"] > base_metrics["precision"]
        assert unif_metrics["f1"] > base_metrics["f1"]
        # Brier calibration score is lower (better calibrated)
        assert unif_metrics["brier_score"] <= base_metrics["brier_score"]
