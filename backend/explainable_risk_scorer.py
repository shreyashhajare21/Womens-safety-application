"""
SafeHer+ Explainable Risk Scoring Engine
------------------------------------------
Standalone, configurable, and explainable risk scoring component that combines
multivariate ML anomaly detection with physical kinematics, environmental context,
journey tracking, and emergency signals.

Key Architectural Guarantees:
1. Anti-Double-Counting: Decouples overlapping sensor/context features between direct
   domain heuristics and the ML Isolation Forest via orthogonalized residual fusion.
2. Neutral Missing Data Policy: Missing or stale telemetry is never treated as evidence
   of threat; data quality degrades confidence rather than inflating danger.
3. Explicit Safety Escalation Policy: High ML scores never trigger external emergency
   SOS dispatches directly without explicit authorization / cancellation countdown.
4. Rich Explainability: Every score is accompanied by granular factor attributions,
   observed vs. baseline values, directional influences, and narrative summaries.
5. Strict Decoupling: Zero dependencies on web controllers, HTTP sessions, or mobile UI.
"""

from __future__ import annotations

import math
from datetime import datetime, timezone
from dataclasses import dataclass, field, asdict
from typing import Dict, Any, List, Optional, Tuple, Union


# ---------------------------------------------------------------------------
# 1. Configuration & Parameter Specification
# ---------------------------------------------------------------------------

@dataclass
class RiskScoringConfig:
    """
    Configurable parameters and decision thresholds for the explainable risk engine.
    Avoids hardcoded magic numbers by exposing tuning knobs for calibration.
    """
    # Classification category thresholds [0.0, 1.0]
    low_threshold: float = 0.35        # Below this is LOW
    medium_threshold: float = 0.65     # Between low and medium is MEDIUM
    high_threshold: float = 0.85       # Between medium and high is HIGH, >= high is CRITICAL

    # Domain fusion weights (sum to 1.0)
    weight_ml_anomaly: float = 0.25    # Multivariate ML anomaly detection
    weight_kinematics: float = 0.25    # Physical motion / fall / struggle signals
    weight_location: float = 0.20      # Risk zone proximity dampened by familiar places
    weight_time: float = 0.10          # Nocturnal vs. daylight routine vulnerability
    weight_route: float = 0.20         # Journey deviation and off-path drift

    # Anti-double counting: correlation dampening factor between ML and raw kinematics
    correlation_dampening: float = 0.15

    # Physical fall signature criteria
    fall_impact_accel_mps2: float = 20.0
    fall_impact_jerk: float = 12.0
    fall_immobility_seconds: float = 8.0

    # Familiar place safety discount (dampens location risk by this ratio)
    familiar_place_dampening: float = 0.40   # 60% reduction in location vulnerability

    # Temporal boundaries (24-hour clock)
    night_start_hour: int = 22
    night_end_hour: int = 5

    # Freshness and reliability tolerances (seconds)
    max_stale_gps_seconds: float = 600.0       # 10 minutes
    max_stale_sensor_seconds: float = 30.0     # 30 seconds
    stale_decay_halflife_seconds: float = 900.0

    # Safety escalation policy
    countdown_seconds: int = 15
    escalation_streak_required: int = 2
    auto_sos_authorized: bool = False          # False by default: ML score never dispatches SOS on its own

    def validate(self) -> None:
        """Validate threshold ordering and weight normalization."""
        if not (0.0 <= self.low_threshold < self.medium_threshold < self.high_threshold <= 1.0):
            raise ValueError(f"Invalid threshold ordering: {self.low_threshold} < {self.medium_threshold} < {self.high_threshold}")
        total_w = self.weight_ml_anomaly + self.weight_kinematics + self.weight_location + self.weight_time + self.weight_route
        if not (0.95 <= total_w <= 1.05):
            raise ValueError(f"Domain weights must sum to approximately 1.0, got {total_w:.3f}")


# ---------------------------------------------------------------------------
# 2. Data Models & Structures
# ---------------------------------------------------------------------------

@dataclass
class ContributingFactor:
    """Detailed attribution for a single signal or environmental factor."""
    factor_id: str
    name: str
    category: str  # "KINEMATIC" | "SPATIAL" | "TEMPORAL" | "BEHAVIORAL" | "ML_MODEL" | "EMERGENCY" | "DATA_QUALITY"
    observed_value: Any
    baseline_value: Any
    normalized_score: float         # 0.0 to 1.0
    weighted_influence: float       # Net point impact on composite score
    direction: str                  # "INCREASES_RISK" | "DECREASES_RISK" | "NEUTRAL"
    severity: str                   # "LOW" | "MODERATE" | "HIGH" | "CRITICAL"
    explanation: str

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


@dataclass
class DataQualityReport:
    """Explicit assessment of data freshness, completeness, and reliability."""
    status: str                     # "COMPLETE" | "DEGRADED" | "STALE" | "MINIMAL"
    confidence_score: float         # 0.0 to 1.0
    missing_fields: List[str] = field(default_factory=list)
    stale_fields: List[str] = field(default_factory=list)
    unreliable_fields: List[str] = field(default_factory=list)
    notes: List[str] = field(default_factory=list)

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


SAFETY_POLICY_DISCLAIMER = (
    "Safety Notice: A high risk score indicates an elevated statistical anomaly and "
    "environmental hazard level, NOT proof that an assault, physical emergency, or crime has occurred. "
    "Automated risk scores must never replace human verification or block emergency response."
)


@dataclass
class ExplainableRiskResult:
    """The structured risk assessment result containing scores, categories, and explanations."""
    risk_score: float               # Fused continuous score in [0.0, 1.0]
    risk_level: str                 # "LOW" | "MEDIUM" | "HIGH" | "CRITICAL"
    risk_category: str              # "LOW" | "MODERATE" | "HIGH" | "CRITICAL"
    legacy_level: str               # "NORMAL" | "SLIGHTLY_UNUSUAL" | "ELEVATED_RISK" | "HIGH_RISK" | "CRITICAL"
    is_anomaly: bool                # True if anomaly or acute danger detected
    should_escalate: bool           # Whether escalation/countdown is recommended
    countdown_seconds: Optional[int]# Duration for false-alarm cancellation banner
    sos_trigger_authorized: bool    # Strictly False unless explicit emergency authorization exists
    data_quality: DataQualityReport
    contributing_factors: List[ContributingFactor]
    summary_explanation: str
    mitigating_factors: List[str]
    escalating_factors: List[str]
    raw_domain_scores: Dict[str, float]
    model_version: str
    scoring_timestamp: str
    safety_disclaimer: str = SAFETY_POLICY_DISCLAIMER

    def to_dict(self) -> Dict[str, Any]:
        res = asdict(self)
        return res


@dataclass
class RiskScoringInput:
    """Standardized input context for the explainable risk scorer."""
    # Temporal telemetry
    timestamp: Optional[datetime] = None
    hour_of_day: Optional[int] = None
    is_weekend: Optional[int] = None
    is_typical_hour_for_user: Optional[bool] = None

    # Spatial / Location telemetry
    lat: Optional[float] = None
    lng: Optional[float] = None
    nearest_risk_zone_dist_m: Optional[float] = None
    is_inside_risk_zone: Optional[bool] = None
    risk_zone_score: Optional[float] = None
    dist_to_frequent_place_m: Optional[float] = None
    is_in_frequent_place: Optional[bool] = None
    location_timestamp: Optional[datetime] = None

    # Kinematics / Motion telemetry
    speed_mps: Optional[float] = None
    accel_mag: Optional[float] = None
    jerk: Optional[float] = None
    gyro_mag: Optional[float] = None
    step_freq: Optional[float] = None
    stationary_seconds: Optional[float] = None
    sensor_timestamp: Optional[datetime] = None

    # Monitored Journey telemetry
    journey_id: Optional[int] = None
    is_journey_active: Optional[bool] = None
    route_deviation_m: Optional[float] = None
    is_route_deviated: Optional[bool] = None
    journey_progress_ratio: Optional[float] = None

    # Explicit Emergency Signals (deterministic hardware / user triggers)
    emergency_signal: Optional[str] = None  # None | "manual_sos" | "voice_confirmed" | "checkin_expired"
    consecutive_high_risk_count: int = 0

    # Optional pre-computed ML anomaly prediction (avoids recomputing if already done)
    precomputed_ml_score: Optional[float] = None
    precomputed_ml_factors: Optional[List[Dict[str, Any]]] = None

    # Permission indicators (Only combine permission-approved signals)
    permission_location: bool = True
    permission_motion: bool = True
    permission_audio: bool = True

    # Voice Distress Telemetry (Acoustic + Keyword Indicators)
    voice_distress_detected: Optional[bool] = False
    voice_distress_confidence: Optional[float] = 0.0
    voice_distress_phrase: Optional[str] = None
    voice_acoustic_stress: Optional[float] = 0.0
    voice_recommended_action: Optional[str] = None

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> RiskScoringInput:
        """Instantiate safely from a loose dictionary, handling missing/invalid fields."""
        valid_keys = cls.__dataclass_fields__.keys()
        filtered = {k: v for k, v in data.items() if k in valid_keys}
        return cls(**filtered)


# ---------------------------------------------------------------------------
# 3. Explainable Risk Scorer Implementation
# ---------------------------------------------------------------------------

class ExplainableRiskScorer:
    """
    Reusable, explainable multi-signal risk scoring engine.
    Integrates the ML Isolation Forest model with physical kinematics,
    environmental context, journey metrics, and emergency policies.
    """

    def __init__(self, config: Optional[RiskScoringConfig] = None, model_path: Optional[str] = None):
        self.config = config or RiskScoringConfig()
        self.config.validate()
        self.model_path = model_path
        self._ml_bundle = None

    def _get_ml_bundle(self):
        """Lazy load of the ML model bundle from risk_model."""
        if self._ml_bundle is None:
            try:
                from risk_model import load_model_bundle, DEFAULT_MODEL_PATH
                path = self.model_path or DEFAULT_MODEL_PATH
                self._ml_bundle = load_model_bundle(path)
            except Exception:
                self._ml_bundle = None
        return self._ml_bundle

    # -----------------------------------------------------------------------
    # Data Quality & Validation Subsystem
    # -----------------------------------------------------------------------
    def _assess_data_quality(
        self,
        inp: RiskScoringInput,
        now: datetime
    ) -> Tuple[DataQualityReport, Dict[str, Any]]:
        """
        Validates telemetry completeness and staleness. Missing fields are neutrally
        imputed rather than flagged as danger.
        """
        missing: List[str] = []
        stale: List[str] = []
        unreliable: List[str] = []
        notes: List[str] = []
        clean: Dict[str, Any] = {}

        confidence = 1.0

        # 1. Location Quality
        if not inp.permission_location:
            notes.append("Location permission not granted by user; spatial hazard neutrally imputed (0.0).")
            clean["has_location"] = False
            clean["loc_decay"] = 0.0
        elif inp.lat is None or inp.lng is None:
            missing.append("location")
            notes.append("Location coordinates missing; spatial hazard assumed neutral (0.0).")
            confidence -= 0.20
            clean["has_location"] = False
            clean["loc_decay"] = 0.0
        else:
            clean["has_location"] = True
            # Sanity coordinate check
            if not (-90.0 <= inp.lat <= 90.0 and -180.0 <= inp.lng <= 180.0):
                unreliable.append("coordinates_out_of_bounds")
                notes.append(f"Coordinates ({inp.lat}, {inp.lng}) out of realistic bounds.")
                clean["has_location"] = False
                clean["loc_decay"] = 0.0
                confidence -= 0.20
            else:
                # Check staleness
                loc_time = inp.location_timestamp or inp.timestamp
                if loc_time:
                    # ensure comparison uses aware/naive consistently
                    delta_s = max(0.0, (now - loc_time).total_seconds())
                    if delta_s > self.config.max_stale_gps_seconds:
                        stale.append("location")
                        # Exponential decay of spatial certainty
                        decay = math.exp(-delta_s / self.config.stale_decay_halflife_seconds)
                        clean["loc_decay"] = decay
                        confidence -= 0.15
                        notes.append(f"Location telemetry is stale ({delta_s/60:.1f} min old); spatial influence decayed.")
                    else:
                        clean["loc_decay"] = 1.0
                else:
                    clean["loc_decay"] = 1.0

        # 2. Kinematic / Sensor Quality
        if not inp.permission_motion:
            notes.append("Motion sensor permission not granted; kinematic risk neutrally imputed (0.0).")
            clean["has_sensors"] = False
        else:
            has_sensors = any(v is not None for v in [inp.accel_mag, inp.jerk, inp.gyro_mag, inp.step_freq])
            if not has_sensors:
                missing.append("motion_sensors")
                notes.append("Motion sensor telemetry unavailable; kinematic risk neutrally imputed (0.0).")
                confidence -= 0.25
                clean["has_sensors"] = False
            else:
                clean["has_sensors"] = True
                sensor_time = inp.sensor_timestamp or inp.timestamp
                if sensor_time:
                    delta_s = max(0.0, (now - sensor_time).total_seconds())
                    if delta_s > self.config.max_stale_sensor_seconds:
                        stale.append("motion_sensors")
                        notes.append(f"Motion sensor telemetry is stale ({delta_s:.0f}s old).")
                        confidence -= 0.10

            # Range checks & sanitization
            if inp.speed_mps is not None:
                if inp.speed_mps < 0.0:
                    unreliable.append("negative_speed")
                    clean["speed_mps"] = 0.0
                elif inp.speed_mps > 50.0:
                    unreliable.append("unrealistic_gps_speed")
                    notes.append(f"GPS speed {inp.speed_mps:.1f} m/s (>180 km/h) clamped; probable multipath spike.")
                    clean["speed_mps"] = 25.0
                    confidence -= 0.15
                else:
                    clean["speed_mps"] = inp.speed_mps
            else:
                clean["speed_mps"] = 0.0

        # 3. Temporal Quality
        hour = inp.hour_of_day
        if hour is None:
            if inp.timestamp is not None:
                hour = inp.timestamp.hour
            else:
                hour = now.hour
        clean["hour_of_day"] = max(0, min(23, int(hour)))

        confidence = max(0.20, min(1.0, round(confidence, 2)))

        if len(missing) == 0 and len(stale) == 0 and len(unreliable) == 0:
            status = "COMPLETE"
        elif len(missing) >= 2 or confidence < 0.50:
            status = "MINIMAL"
        elif len(stale) > 0:
            status = "STALE"
        else:
            status = "DEGRADED"

        report = DataQualityReport(
            status=status,
            confidence_score=confidence,
            missing_fields=missing,
            stale_fields=stale,
            unreliable_fields=unreliable,
            notes=notes
        )
        return report, clean

    # -----------------------------------------------------------------------
    # Domain Signal Evaluators
    # -----------------------------------------------------------------------
    def _evaluate_location_risk(
        self,
        inp: RiskScoringInput,
        clean: Dict[str, Any]
    ) -> Tuple[float, Optional[ContributingFactor], Optional[ContributingFactor]]:
        """
        Evaluates geospatial vulnerability. Dampened significantly if the user
        is inside a recognized safe/frequent place (home, office).
        """
        if not clean.get("has_location", False):
            factor = ContributingFactor(
                factor_id="location_risk",
                name="Location Hazard",
                category="SPATIAL",
                observed_value="Not available",
                baseline_value="Safe/Neutral",
                normalized_score=0.0,
                weighted_influence=0.0,
                direction="NEUTRAL",
                severity="LOW",
                explanation="Location telemetry unavailable. Treated as neutral normal (missing data does not imply danger)."
            )
            return 0.0, factor, None

        loc_decay = clean.get("loc_decay", 1.0)
        is_inside_zone = bool(inp.is_inside_risk_zone)
        zone_dist = inp.nearest_risk_zone_dist_m
        zone_score = inp.risk_zone_score if inp.risk_zone_score is not None else 0.70

        # Raw proximity risk
        if is_inside_zone:
            raw_loc = zone_score
            dist_desc = "Inside designated high-risk area"
        elif zone_dist is not None:
            if zone_dist <= 200.0:
                raw_loc = zone_score * (1.0 - (zone_dist / 250.0) * 0.4)
                dist_desc = f"In close proximity ({zone_dist:.0f}m) to risk zone"
            elif zone_dist <= 800.0:
                raw_loc = zone_score * max(0.1, (1.0 - zone_dist / 800.0) * 0.5)
                dist_desc = f"Moderate proximity ({zone_dist:.0f}m) to risk zone"
            else:
                raw_loc = 0.05
                dist_desc = f"Far from known risk zones ({zone_dist:.0f}m)"
        else:
            raw_loc = 0.10
            dist_desc = "Standard area, no risk zones nearby"

        # Apply staleness decay
        loc_score = raw_loc * loc_decay

        # Mitigating factor: Familiar Place discount
        mitigating_factor = None
        is_familiar = bool(inp.is_in_frequent_place) or (
            inp.dist_to_frequent_place_m is not None and inp.dist_to_frequent_place_m <= 150.0
        )

        if is_familiar:
            original = loc_score
            loc_score *= self.config.familiar_place_dampening
            mitigating_factor = ContributingFactor(
                factor_id="familiar_place_mitigation",
                name="Familiar Place Safety Mitigation",
                category="SPATIAL",
                observed_value=f"{inp.dist_to_frequent_place_m:.0f}m to familiar place" if inp.dist_to_frequent_place_m is not None else "Inside frequent place",
                baseline_value="Unfamiliar territory",
                normalized_score=round(loc_score, 3),
                weighted_influence=round(-1.0 * (original - loc_score) * self.config.weight_location, 3),
                direction="DECREASES_RISK",
                severity="LOW",
                explanation="User is within a known routine/safe location (home/work), dampening location vulnerability."
            )

        loc_score = min(1.0, max(0.0, loc_score))
        severity = "CRITICAL" if loc_score >= 0.8 else ("HIGH" if loc_score >= 0.6 else ("MODERATE" if loc_score >= 0.3 else "LOW"))
        weighted_inf = round(loc_score * self.config.weight_location, 3)

        main_factor = ContributingFactor(
            factor_id="location_risk",
            name="Location Hazard",
            category="SPATIAL",
            observed_value=dist_desc,
            baseline_value="Neutral safe sector",
            normalized_score=round(loc_score, 3),
            weighted_influence=weighted_inf,
            direction="INCREASES_RISK" if loc_score > 0.35 else "NEUTRAL",
            severity=severity,
            explanation=f"{dist_desc}. Environmental location hazard evaluated at {loc_score:.2f}."
        )

        return loc_score, main_factor, mitigating_factor

    def _evaluate_temporal_risk(
        self,
        inp: RiskScoringInput,
        clean: Dict[str, Any]
    ) -> Tuple[float, ContributingFactor]:
        """
        Evaluates vulnerability related to time-of-day. Nocturnal hours elevate risk,
        unless the user's historical profile indicates this is a routine hour for them.
        """
        hour = clean["hour_of_day"]
        is_night = (hour >= self.config.night_start_hour) or (hour <= self.config.night_end_hour)
        is_typical = bool(inp.is_typical_hour_for_user)

        if is_typical:
            t_score = 0.10
            desc = f"{hour:02d}:00 (Learned typical activity hour)"
            explanation = f"Hour {hour:02d}:00 aligns with the user's documented routine; temporal risk remains low."
            direction = "NEUTRAL"
            severity = "LOW"
        elif is_night:
            t_score = 0.65
            desc = f"{hour:02d}:00 (Off-hours nocturnal window)"
            explanation = f"Nocturnal movement at {hour:02d}:00 without established routine indicates elevated temporal vulnerability."
            direction = "INCREASES_RISK"
            severity = "MODERATE"
        else:
            t_score = 0.20
            desc = f"{hour:02d}:00 (Daylight non-routine)"
            explanation = f"Daylight movement at {hour:02d}:00 presents minimal inherent temporal threat."
            direction = "NEUTRAL"
            severity = "LOW"

        weighted_inf = round(t_score * self.config.weight_time, 3)
        factor = ContributingFactor(
            factor_id="time_of_day",
            name="Temporal Vulnerability",
            category="TEMPORAL",
            observed_value=desc,
            baseline_value="Regular daytime hours (08:00 - 18:00)",
            normalized_score=t_score,
            weighted_influence=weighted_inf,
            direction=direction,
            severity=severity,
            explanation=explanation
        )
        return t_score, factor

    def _evaluate_journey_risk(
        self,
        inp: RiskScoringInput
    ) -> Tuple[float, ContributingFactor]:
        """
        Evaluates journey deviations and unexpected detours during an active journey.
        """
        if not inp.is_journey_active:
            factor = ContributingFactor(
                factor_id="route_deviation",
                name="Journey Route Status",
                category="BEHAVIORAL",
                observed_value="No active journey",
                baseline_value="On planned route",
                normalized_score=0.0,
                weighted_influence=0.0,
                direction="NEUTRAL",
                severity="LOW",
                explanation="No monitored journey is currently active; route deviation is not applicable."
            )
            return 0.0, factor

        dev_m = inp.route_deviation_m or 0.0
        # Standard tolerance: 100m normal, 400m+ high deviation
        if dev_m <= 100.0:
            dev_score = 0.05
            severity = "LOW"
            dir_str = "NEUTRAL"
            desc = f"Nominal path ({dev_m:.0f}m deviation)"
            expl = f"User is following the planned route closely (deviation: {dev_m:.0f}m)."
        elif dev_m <= 400.0:
            dev_score = 0.10 + 0.60 * ((dev_m - 100.0) / 300.0)
            severity = "MODERATE"
            dir_str = "INCREASES_RISK"
            desc = f"Moderate route divergence ({dev_m:.0f}m deviation)"
            expl = f"User has drifted {dev_m:.0f}m from the designated corridor."
        else:
            dev_score = min(1.0, 0.70 + 0.30 * min(1.0, (dev_m - 400.0) / 600.0))
            severity = "HIGH"
            dir_str = "INCREASES_RISK"
            desc = f"Severe route deviation ({dev_m:.0f}m deviation)"
            expl = f"Significant off-route departure detected ({dev_m:.0f}m), suggesting potential abduction, disorientation, or distress."

        weighted_inf = round(dev_score * self.config.weight_route, 3)
        factor = ContributingFactor(
            factor_id="route_deviation",
            name="Journey Route Status",
            category="BEHAVIORAL",
            observed_value=desc,
            baseline_value="On designated path (<100m deviation)",
            normalized_score=round(dev_score, 3),
            weighted_influence=weighted_inf,
            direction=dir_str,
            severity=severity,
            explanation=expl
        )
        return dev_score, factor

    def _evaluate_kinematic_risk(
        self,
        inp: RiskScoringInput,
        clean: Dict[str, Any]
    ) -> Tuple[float, bool, ContributingFactor]:
        """
        Evaluates physical movement signals (impacts, struggle, falls, prolonged stillness).
        Detects acute physical fall signature: severe impact followed by post-impact immobility.
        """
        if not clean.get("has_sensors", False):
            factor = ContributingFactor(
                factor_id="kinematic_anomaly",
                name="Kinematic Distress & Motion",
                category="KINEMATIC",
                observed_value="Sensors not active",
                baseline_value="Calm resting motion (9.8 m/s²)",
                normalized_score=0.0,
                weighted_influence=0.0,
                direction="NEUTRAL",
                severity="LOW",
                explanation="No motion telemetry provided. Missing motion data is neutrally handled and does not infer physical harm."
            )
            return 0.0, False, factor

        accel = inp.accel_mag if inp.accel_mag is not None else 9.8
        jerk = inp.jerk if inp.jerk is not None else 1.5
        gyro = inp.gyro_mag if inp.gyro_mag is not None else 0.8
        still_s = inp.stationary_seconds if inp.stationary_seconds is not None else 0.0
        step_freq = inp.step_freq if inp.step_freq is not None else 0.0

        # Physical fall condition: violent shock + stillness post-impact
        is_fall_signature = (
            (accel >= self.config.fall_impact_accel_mps2 or jerk >= self.config.fall_impact_jerk) and
            (still_s >= self.config.fall_immobility_seconds)
        )

        # Athletic running guard: rhythmic high-cadence footsteps and continuous motion without post-impact immobility
        is_athletic_running = (step_freq >= 1.8) and (still_s <= 2.0) and (accel < 28.0) and (jerk < 18.0)

        # Impact component: scaled by excess over normal gravity (9.8 m/s²)
        impact_norm = min(1.0, max(0.0, (accel - 9.8) / 25.0))
        jerk_norm = min(1.0, max(0.0, jerk / 20.0))
        gyro_norm = min(1.0, max(0.0, gyro / 15.0))

        # Immobility component: 120s stationary = maximum concern
        still_norm = min(1.0, max(0.0, still_s / 120.0))

        if is_fall_signature:
            k_score = 0.95
            severity = "CRITICAL"
            dir_str = "INCREASES_RISK"
            desc = f"Fall/Impact Detected ({accel:.1f} m/s², {jerk:.1f} jerk) followed by {still_s:.1f}s immobility"
            expl = "Acute physical fall signature identified: high-g deceleration impact followed by prolonged post-impact stillness."
        elif is_athletic_running:
            k_score = 0.12
            severity = "LOW"
            dir_str = "NEUTRAL"
            desc = f"Rhythmic running / athletic cadence ({step_freq:.1f} Hz, {accel:.1f} m/s²)"
            expl = "Continuous high-cadence footsteps and lack of post-impact stillness indicate normal athletic jogging/running rather than struggle or fall."
        elif accel >= 20.0 or jerk >= 12.0 or gyro >= 8.0:
            # Struggle / violent motion without prolonged immobility
            k_score = min(0.85, 0.45 + 0.35 * impact_norm + 0.25 * jerk_norm)
            severity = "HIGH"
            dir_str = "INCREASES_RISK"
            desc = f"Violent erratic motion ({accel:.1f} m/s², {jerk:.1f} jerk, {gyro:.1f} rad/s)"
            expl = "Violent physical perturbation detected, indicating possible struggle, abrupt stop, or sudden acceleration."
        elif still_s >= 180.0:
            # Prolonged stationary state without prior shock
            k_score = min(0.40, still_norm * 0.40)
            severity = "MODERATE" if k_score >= 0.30 else "LOW"
            dir_str = "INCREASES_RISK" if k_score >= 0.30 else "NEUTRAL"
            desc = f"Stationary for {still_s:.0f} seconds"
            expl = f"Prolonged stationary duration ({still_s:.0f}s) noted; without physical impact, this reflects normal pause/waiting."
        else:
            k_score = 0.08
            severity = "LOW"
            dir_str = "NEUTRAL"
            desc = f"Normal movement ({accel:.1f} m/s², {jerk:.1f} jerk)"
            expl = "Physical sensor readings fall within typical human locomotion parameters (walking/sitting/transit)."

        weighted_inf = round(k_score * self.config.weight_kinematics, 3)
        factor = ContributingFactor(
            factor_id="kinematic_anomaly",
            name="Kinematic Distress & Motion",
            category="KINEMATIC",
            observed_value=desc,
            baseline_value="1g gravity (9.8 m/s²), jerk < 3.0",
            normalized_score=round(k_score, 3),
            weighted_influence=weighted_inf,
            direction=dir_str,
            severity=severity,
            explanation=expl
        )
        return k_score, is_fall_signature, factor

    def _evaluate_ml_anomaly(
        self,
        inp: RiskScoringInput,
        clean: Dict[str, Any]
    ) -> Tuple[float, List[ContributingFactor]]:
        """
        Integrates the trained Isolation Forest anomaly detection model.
        Captures multivariate outliers across kinematics, geography, and timing.
        """
        # If precomputed ML score is supplied, reuse it directly
        if inp.precomputed_ml_score is not None:
            score = max(0.0, min(1.0, float(inp.precomputed_ml_score)))
            factors: List[ContributingFactor] = []
            if inp.precomputed_ml_factors:
                for idx, item in enumerate(inp.precomputed_ml_factors):
                    f_name = item.get("factor", f"ml_feature_{idx}")
                    factors.append(ContributingFactor(
                        factor_id=f"ml_{f_name}",
                        name=f"ML Outlier: {f_name}",
                        category="ML_MODEL",
                        observed_value=item.get("observed_value", "Unknown"),
                        baseline_value=item.get("baseline_value", "Normal"),
                        normalized_score=score,
                        weighted_influence=round(score * self.config.weight_ml_anomaly / max(1, len(inp.precomputed_ml_factors)), 3),
                        direction="INCREASES_RISK" if score > 0.40 else "NEUTRAL",
                        severity=item.get("deviation_severity", "MODERATE"),
                        explanation=f"Machine learning anomaly model identified significant deviation in feature '{f_name}'."
                    ))
            if not factors:
                factors.append(ContributingFactor(
                    factor_id="ml_isolation_forest",
                    name="ML Isolation Forest Anomaly",
                    category="ML_MODEL",
                    observed_value=f"Anomaly score: {score:.3f}",
                    baseline_value="Nominal routine (<0.35)",
                    normalized_score=score,
                    weighted_influence=round(score * self.config.weight_ml_anomaly, 3),
                    direction="INCREASES_RISK" if score > 0.40 else "NEUTRAL",
                    severity="HIGH" if score >= 0.65 else ("MODERATE" if score >= 0.40 else "LOW"),
                    explanation=f"Pre-computed machine learning anomaly model score: {score:.3f}."
                ))
            return score, factors

        # Otherwise, invoke predict_risk from risk_model if available
        bundle = self._get_ml_bundle()
        if bundle is None:
            # Fallback neutral estimation when joblib bundle is unavailable
            return 0.15, [ContributingFactor(
                factor_id="ml_isolation_forest",
                name="ML Isolation Forest Anomaly",
                category="ML_MODEL",
                observed_value="Model bundle standby",
                baseline_value="Nominal routine (<0.35)",
                normalized_score=0.15,
                weighted_influence=round(0.15 * self.config.weight_ml_anomaly, 3),
                direction="NEUTRAL",
                severity="LOW",
                explanation="Model bundle not loaded; utilizing neutral default baseline (missing model does not inflate danger)."
            )]

        # Assemble feature dict for predict_risk
        feature_dict = {
            "hour_of_day": clean["hour_of_day"],
            "is_weekend": inp.is_weekend if inp.is_weekend is not None else 0.0,
            "speed_mps": clean.get("speed_mps") or 1.4,
            "nearest_risk_zone_dist_m": inp.nearest_risk_zone_dist_m if inp.nearest_risk_zone_dist_m is not None else 1500.0,
            "is_inside_risk_zone": 1.0 if inp.is_inside_risk_zone else 0.0,
            "accel_mag": inp.accel_mag if inp.accel_mag is not None else 9.8,
            "jerk": inp.jerk if inp.jerk is not None else 1.5,
            "gyro_mag": inp.gyro_mag if inp.gyro_mag is not None else 0.8,
            "step_freq": inp.step_freq if inp.step_freq is not None else 1.6,
            "stationary_seconds": inp.stationary_seconds if inp.stationary_seconds is not None else 15.0,
            "dist_to_frequent_place_m": inp.dist_to_frequent_place_m if inp.dist_to_frequent_place_m is not None else 50.0,
            "is_in_frequent_place": 1.0 if inp.is_in_frequent_place else 0.0,
            "route_deviation_m": inp.route_deviation_m if inp.route_deviation_m is not None else 0.0
        }

        try:
            from risk_model import predict_risk
            pred = predict_risk(feature_dict, model_path=self.model_path or bundle.get("path"))
            score = pred.anomaly_score
            factors = []

            for c in pred.contributing_factors:
                f_name = c.get("factor", "feature")
                factors.append(ContributingFactor(
                    factor_id=f"ml_{f_name}",
                    name=f"ML Outlier: {f_name.replace('_', ' ').title()}",
                    category="ML_MODEL",
                    observed_value=c.get("observed_value"),
                    baseline_value=c.get("baseline_value"),
                    normalized_score=score,
                    weighted_influence=round(score * self.config.weight_ml_anomaly / max(1, len(pred.contributing_factors)), 3),
                    direction="INCREASES_RISK" if score > 0.40 else "NEUTRAL",
                    severity=c.get("deviation_severity", "MODERATE"),
                    explanation=f"Machine learning anomaly model identified statistical outlier in {f_name} (observed {c.get('observed_value')} vs baseline {c.get('baseline_value')})."
                ))

            if not factors:
                factors.append(ContributingFactor(
                    factor_id="ml_isolation_forest",
                    name="ML Isolation Forest Anomaly",
                    category="ML_MODEL",
                    observed_value=f"Continuous score: {score:.3f}",
                    baseline_value="Nominal routine (<0.35)",
                    normalized_score=score,
                    weighted_influence=round(score * self.config.weight_ml_anomaly, 3),
                    direction="INCREASES_RISK" if score > 0.40 else "NEUTRAL",
                    severity="HIGH" if score >= 0.65 else ("MODERATE" if score >= 0.40 else "LOW"),
                    explanation=f"Calibrated Isolation Forest evaluates multivariate observation profile at anomaly score {score:.3f}."
                ))

            return score, factors
        except Exception:
            return 0.15, [ContributingFactor(
                factor_id="ml_isolation_forest",
                name="ML Isolation Forest Anomaly",
                category="ML_MODEL",
                observed_value="Execution fallback",
                baseline_value="Nominal routine (<0.35)",
                normalized_score=0.15,
                weighted_influence=round(0.15 * self.config.weight_ml_anomaly, 3),
                direction="NEUTRAL",
                severity="LOW",
                explanation="Model prediction fallback engaged; neutral baseline applied."
            )]

    # -----------------------------------------------------------------------
    # Anti-Double-Counting Fusion & Final Scoring
    # -----------------------------------------------------------------------
    def score(
        self,
        input_data: Union[RiskScoringInput, Dict[str, Any]],
        now: Optional[datetime] = None
    ) -> ExplainableRiskResult:
        """
        Executes complete multi-signal fusion, anti-double-counting synthesis,
        classification, escalation check, and human-readable explanation generation.
        """
        if isinstance(input_data, dict):
            inp = RiskScoringInput.from_dict(input_data)
        else:
            inp = input_data

        now_dt = now or inp.timestamp or datetime.now(timezone.utc)

        # Step 1: Data quality assessment
        data_quality, clean = self._assess_data_quality(inp, now_dt)

        # Step 2: Individual domain evaluation
        loc_score, loc_factor, loc_mitigation = self._evaluate_location_risk(inp, clean)
        time_score, time_factor = self._evaluate_temporal_risk(inp, clean)
        route_score, route_factor = self._evaluate_journey_risk(inp)
        kin_score, is_fall_sig, kin_factor = self._evaluate_kinematic_risk(inp, clean)
        ml_score, ml_factors = self._evaluate_ml_anomaly(inp, clean)

        # Step 3: Anti-Double-Counting Signal Fusion
        # Correlated physical distress: ML anomaly and Kinematic sensor readings both measure movement.
        # To avoid double-counting, we take the dominant physical signal plus a dampened corroboration bonus:
        gamma = self.config.correlation_dampening
        physical_fused = max(kin_score, ml_score * 0.9) + gamma * min(kin_score, ml_score * 0.9)
        physical_fused = min(1.0, max(0.0, physical_fused))

        # Contextual environmental prior:
        context_prior = (
            self.config.weight_location * loc_score +
            self.config.weight_time * time_score +
            self.config.weight_route * route_score
        ) / (self.config.weight_location + self.config.weight_time + self.config.weight_route)

        # ML residual interaction: captures non-linear synergies beyond individual kinematic/context extremes
        ml_residual = max(0.0, ml_score - 0.7 * max(kin_score, loc_score, route_score))

        # Weighted combination of independent dimensions
        w_phys = self.config.weight_kinematics + self.config.weight_ml_anomaly * 0.6
        w_ctx = self.config.weight_location + self.config.weight_time + self.config.weight_route
        w_res = self.config.weight_ml_anomaly * 0.4
        total_w = w_phys + w_ctx + w_res

        fused_score = (w_phys * physical_fused + w_ctx * context_prior + w_res * ml_residual) / total_w

        # Step 4: Deterministic Overrides and Acute Signature Rules
        has_emergency_signal = inp.emergency_signal in ["manual_sos", "voice_confirmed", "checkin_expired"]
        emergency_factor: Optional[ContributingFactor] = None

        if has_emergency_signal:
            fused_score = 1.0
            emergency_factor = ContributingFactor(
                factor_id="emergency_signal_override",
                name="Hardware/Voice Emergency Trigger",
                category="EMERGENCY",
                observed_value=f"Trigger Type: {inp.emergency_signal}",
                baseline_value="No active distress signal",
                normalized_score=1.0,
                weighted_influence=1.0,
                direction="INCREASES_RISK",
                severity="CRITICAL",
                explanation=f"Explicit emergency signal ({inp.emergency_signal}) received. Immediate safety override activated."
            )
        elif is_fall_sig:
            # Physical fall signature floor: violent deceleration impact followed by stillness
            fused_score = max(fused_score, 0.88)
        elif kin_score >= 0.70:
            # Severe violent physical struggle / impact: physical danger floor prevents contextual drown-out
            fused_score = max(fused_score, kin_score * 0.80)

        # Voice Distress Signal Evaluation (Multimodal contextual fusion)
        voice_factor: Optional[ContributingFactor] = None
        voice_conf = inp.voice_distress_confidence or 0.0
        if not inp.permission_audio:
            voice_conf = 0.0
            data_quality.notes.append("Audio permission not granted or voice distress disabled; audio signals omitted.")

        if (inp.voice_distress_detected or voice_conf > 0.0) and inp.permission_audio:
            phrase = inp.voice_distress_phrase or "distress indicator"
            acoustic_stress = inp.voice_acoustic_stress or 0.0
            ctx_baseline = 0.5 * context_prior + 0.5 * physical_fused

            if voice_conf >= 0.75:
                if ctx_baseline >= 0.40:
                    fused_score = max(fused_score, 0.90)
                    severity = "CRITICAL"
                    expl = (f"Voice distress phrase '{phrase}' detected (confidence: {voice_conf:.2f}, acoustic stress: {acoustic_stress:.2f}). "
                            f"Corroborated by elevated contextual/physical risk ({ctx_baseline:.2f}) -> High danger confirmed.")
                else:
                    # In safe daytime familiar environment, keyword alone triggers confirmation rather than immediate auto-dispatch
                    fused_score = max(fused_score, 0.65)
                    severity = "HIGH"
                    expl = (f"Voice distress phrase '{phrase}' detected (confidence: {voice_conf:.2f}), "
                            f"but ambient environmental risk is low ({ctx_baseline:.2f}). User confirmation recommended.")
            elif voice_conf >= 0.45:
                if ctx_baseline >= 0.60:
                    fused_score = max(fused_score, 0.75)
                    severity = "HIGH"
                    expl = f"Partial distress indicator '{phrase}' corroborated by significant environmental hazard ({ctx_baseline:.2f})."
                else:
                    fused_score = max(fused_score, 0.35)
                    severity = "MODERATE"
                    expl = f"Possible distress keyword '{phrase}' in routine context; monitored as non-critical anomaly."
            else:
                severity = "LOW"
                expl = f"Acoustic/voice signal below operational distress threshold (confidence: {voice_conf:.2f})."

            voice_factor = ContributingFactor(
                factor_id="voice_distress_indicator",
                name="Voice Distress Signal",
                category="VOICE_DISTRESS",
                observed_value=f"Phrase: '{phrase}' (conf: {voice_conf:.2f}, stress: {acoustic_stress:.2f})",
                baseline_value="Nominal speech (<0.20)",
                normalized_score=round(voice_conf, 3),
                weighted_influence=round(voice_conf * 0.35, 3),
                direction="INCREASES_RISK" if voice_conf >= 0.45 else "NEUTRAL",
                severity=severity,
                explanation=expl
            )

        # Low-confidence and noisy telemetry safeguard (Requirement 6)
        # Prevents degraded/stale data from falsely escalating to CRITICAL emergency
        if data_quality.confidence_score < 0.60 and not has_emergency_signal and not is_fall_sig:
            if fused_score > 0.75:
                fused_score = 0.75
                data_quality.notes.append("Critical emergency score capped at 0.75 due to degraded telemetry confidence.")

        final_score = round(min(1.0, max(0.0, fused_score)), 3)

        # Step 5: Risk Categorization & Backward Compatibility
        if final_score < self.config.low_threshold:
            risk_level = "LOW"
            risk_category = "LOW"
            legacy_level = "NORMAL" if final_score < 0.20 else "SLIGHTLY_UNUSUAL"
        elif final_score < self.config.medium_threshold:
            risk_level = "MEDIUM"
            risk_category = "MODERATE"
            legacy_level = "ELEVATED_RISK"
        elif final_score < self.config.high_threshold:
            risk_level = "HIGH"
            risk_category = "HIGH"
            legacy_level = "HIGH_RISK"
        else:
            risk_level = "CRITICAL"
            risk_category = "CRITICAL"
            legacy_level = "CRITICAL"

        # Explicit safeguard check on risk_level
        if data_quality.confidence_score < 0.60 and not has_emergency_signal and not is_fall_sig:
            if risk_level == "CRITICAL":
                risk_level = "HIGH"
                risk_category = "HIGH"
                legacy_level = "HIGH_RISK"

        is_anomaly = (final_score >= self.config.medium_threshold) or is_fall_sig or has_emergency_signal

        # Step 6: Safety Escalation Policy Enforcement
        # Rule: A model score ALONE never automatically dispatches an external SOS.
        # It initiates an escalation recommendation with a false-alarm cancellation countdown.
        streak_met = inp.consecutive_high_risk_count >= self.config.escalation_streak_required
        voice_prompt = bool(inp.voice_distress_detected and (inp.voice_distress_confidence or 0.0) >= 0.75)
        should_escalate = (risk_level == "CRITICAL") or (risk_level == "HIGH" and (streak_met or voice_prompt)) or is_fall_sig or has_emergency_signal

        countdown = self.config.countdown_seconds if should_escalate else None

        # SOS dispatch authorization: ONLY authorized if explicit emergency signal exists,
        # OR if explicitly authorized by config policy AND streak requirement is satisfied.
        sos_authorized = False
        if has_emergency_signal:
            sos_authorized = True
        elif self.config.auto_sos_authorized and streak_met and risk_level == "CRITICAL":
            sos_authorized = True

        # Step 7: Assemble Contributing Factors
        all_factors: List[ContributingFactor] = []
        if emergency_factor:
            all_factors.append(emergency_factor)
        if voice_factor:
            all_factors.append(voice_factor)
        all_factors.append(kin_factor)
        all_factors.extend(ml_factors)
        all_factors.append(loc_factor)
        if loc_mitigation:
            all_factors.append(loc_mitigation)
        all_factors.append(time_factor)
        all_factors.append(route_factor)

        # Add data quality factor if degraded or stale
        if data_quality.status != "COMPLETE":
            all_factors.append(ContributingFactor(
                factor_id="data_quality_assessment",
                name="Data Completeness & Reliability",
                category="DATA_QUALITY",
                observed_value=f"Status: {data_quality.status} (Confidence: {data_quality.confidence_score:.2f})",
                baseline_value="Complete, real-time sensor & spatial telemetry",
                normalized_score=0.0,
                weighted_influence=0.0,
                direction="NEUTRAL",
                severity="MODERATE" if data_quality.status in ["DEGRADED", "STALE"] else "LOW",
                explanation=f"Telemetry status is {data_quality.status}. Missing or stale fields were neutrally handled without assuming danger."
            ))

        # Filter and sort factors by influence
        escalating = [f.name for f in all_factors if f.direction == "INCREASES_RISK"]
        mitigating = [f.name for f in all_factors if f.direction == "DECREASES_RISK"]

        # Sort factors by severity and magnitude of influence
        severity_rank = {"CRITICAL": 4, "HIGH": 3, "MODERATE": 2, "LOW": 1}
        all_factors.sort(key=lambda f: (severity_rank.get(f.severity, 0), abs(f.weighted_influence)), reverse=True)

        # Step 8: Narrative Explanation Construction
        summary_lines: List[str] = [
            f"Overall Risk Assessment: {risk_level} (Score: {final_score:.2f})."
        ]

        if has_emergency_signal:
            summary_lines.append(f"Immediate escalation triggered by explicit emergency signal '{inp.emergency_signal}'.")
        elif is_fall_sig:
            summary_lines.append(
                f"Primary escalation driver: Acute physical fall signature (impact followed by prolonged stillness of {inp.stationary_seconds:.1f}s)."
            )
        else:
            top_factors = [f for f in all_factors if f.direction == "INCREASES_RISK"][:2]
            if top_factors:
                contributors = ", ".join([f"{f.name} ({f.observed_value})" for f in top_factors])
                summary_lines.append(f"Key risk contributors: {contributors}.")
            else:
                summary_lines.append("Telemetry reflects nominal routine motion with no concerning spatial or behavioral deviations.")

        if mitigating:
            summary_lines.append(f"Mitigating factors: {', '.join(mitigating)} reduced environmental exposure.")

        if data_quality.notes:
            summary_lines.append(f"Data quality notes: {data_quality.notes[0]}")

        if should_escalate:
            summary_lines.append(
                f"Safety policy recommendation: Escalation advised with {self.config.countdown_seconds}s cancellation countdown."
            )
        else:
            summary_lines.append("No active escalation required.")

        summary_explanation = " ".join(summary_lines)

        raw_scores = {
            "kinematic_score": round(kin_score, 3),
            "ml_anomaly_score": round(ml_score, 3),
            "location_score": round(loc_score, 3),
            "temporal_score": round(time_score, 3),
            "journey_score": round(route_score, 3),
            "physical_fused": round(physical_fused, 3),
            "context_prior": round(context_prior, 3),
            "composite_score": final_score
        }

        return ExplainableRiskResult(
            risk_score=final_score,
            risk_level=risk_level,
            risk_category=risk_category,
            legacy_level=legacy_level,
            is_anomaly=is_anomaly,
            should_escalate=should_escalate,
            countdown_seconds=countdown,
            sos_trigger_authorized=sos_authorized,
            data_quality=data_quality,
            contributing_factors=all_factors,
            summary_explanation=summary_explanation,
            mitigating_factors=mitigating,
            escalating_factors=escalating,
            raw_domain_scores=raw_scores,
            model_version="2.1.0",
            scoring_timestamp=now_dt.isoformat(),
            safety_disclaimer=SAFETY_POLICY_DISCLAIMER
        )
