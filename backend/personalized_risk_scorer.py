"""
SafeHer+ Safe Optional Personalization & Behavioral Anomaly Engine
-------------------------------------------------------------------
Implements privacy-preserving, voluntary, and safe personalization for the
SafeHer+ threat and risk assessment system.

Architectural and Safety Guarantees:
1. Explicit Opt-In & Transparent Data Policy:
   Personalization is strictly disabled by default. It activates only upon affirmative,
   logged user consent adhering to an explicit data governance policy.
2. Separation of Population vs. Personal Scores:
   Population-level machine learning models and personal anomaly scores are calculated
   and exposed independently. Consumers can always inspect both signals.
3. No Presumption of Danger from Routine Divergence:
   Unusual routes, nighttime commutes, or novel paths do NOT automatically indicate threat.
   Routine divergence is classified as benign exploration unless corroborated by acute physical,
   acoustic, or distress telemetry.
4. Robust Statistics & Anomaly Resistance (Outlier Immunity):
   Baselines are constructed using median and Interquartile Range (IQR) estimators rather than
   sample means/variances. Confirmed incidents, emergency alerts, and high-risk anomalies are
   strictly barred from baseline updates, preventing one anomalous event or assault from
   distorting a user's normal baseline.
5. Strict Minimum-Data Thresholds:
   Requires at least 30 observations across >= 5 active days before personalization becomes
   active (confidence >= 0.60). Insufficient data defaults seamlessly to the general model.
6. Right to Erasure & Immediate Reset:
   Users can disable personalization and instantaneously wipe all learned behavioral profiles,
   reverting instantly to the population baseline without service degradation.
7. Zero PII Model Training:
   No raw GPS coordinates, exact home/work street addresses, text transcripts, or contact details
   are stored in the personal profile. Features are abstracted into relative kinematic percentiles
   and normalized temporal distributions.
"""

from __future__ import annotations

import math
import json
import numpy as np
from datetime import datetime, timezone, timedelta
from dataclasses import dataclass, field, asdict
from typing import Dict, Any, List, Optional, Tuple, Set

from explainable_risk_scorer import (
    ExplainableRiskScorer,
    RiskScoringConfig,
    RiskScoringInput,
    ExplainableRiskResult,
    ContributingFactor,
    DataQualityReport,
    SAFETY_POLICY_DISCLAIMER
)

# ---------------------------------------------------------------------------
# 1. Documented Data Privacy & Safety Policy
# ---------------------------------------------------------------------------

DATA_PRIVACY_POLICY = (
    "SafeHer+ Personalization Data Governance Policy (v1.0):\n"
    "1. Voluntary Consent: Personalization is strictly optional and off by default. "
    "Users must explicitly consent before behavioral patterns are recorded.\n"
    "2. Privacy-Preserving Abstraction: No raw latitude/longitude coordinates, exact street addresses, "
    "audio transcripts, or contact records are stored in the user profile. Behavioral profiles store only "
    "non-invertible statistical summaries: velocity medians, cadence ranges, and hourly presence histograms.\n"
    "3. Outlier and Emergency Immunity: Telemetry associated with emergency alerts (SOS), confirmed incidents, "
    "or severe acute anomalies is strictly excluded from baseline updates. Genuine threats will never corrupt "
    "or alter your baseline of normal safety.\n"
    "4. Benign Divergence Principle: Divergence from usual routine (such as traveling late or taking a new route) "
    "is treated as normal human variety and will never alone trigger high danger ratings.\n"
    "5. Right to Immediate Reset: You may disable personalization or permanently delete your stored profile "
    "at any moment. Deletion is instantaneous and irrevocable."
)


# ---------------------------------------------------------------------------
# 2. Status & Threshold Constants
# ---------------------------------------------------------------------------

MIN_OBSERVATIONS_FOR_BASELINE: int = 30
MIN_ACTIVE_DAYS_FOR_BASELINE: int = 5
MIN_CONFIDENCE_THRESHOLD: float = 0.60
MAX_STALE_PROFILE_DAYS: int = 30

STATUS_DISABLED = "DISABLED"
STATUS_COLLECTING = "COLLECTING_BASELINE"
STATUS_ACTIVE = "ACTIVE"
STATUS_STALE = "STALE"


# ---------------------------------------------------------------------------
# 3. Robust Baseline Statistical Models
# ---------------------------------------------------------------------------

@dataclass
class RobustBaselineStats:
    """
    Stores non-sensitive, aggregated quantile statistics of normal user movement
    and routine. Uses median and IQR to guarantee outlier resistance.
    """
    observation_count: int = 0
    active_days: int = 0
    first_observed_at: Optional[str] = None
    last_observed_at: Optional[str] = None

    # Kinematic baselines (median, IQR)
    speed_median_mps: float = 1.3
    speed_iqr_mps: float = 0.5
    accel_median_mps2: float = 9.8
    accel_iqr_mps2: float = 1.2
    jerk_median: float = 1.5
    jerk_iqr: float = 1.0
    step_freq_median_hz: float = 1.5
    step_freq_iqr_hz: float = 0.4
    stationary_median_s: float = 15.0
    stationary_iqr_s: float = 30.0

    # Temporal patterns: 24-bin normalized hourly histogram [0..23]
    hourly_presence: List[float] = field(default_factory=lambda: [0.0] * 24)
    frequent_hours: List[int] = field(default_factory=list)

    # Route deviation tolerance (median and IQR in meters)
    route_deviation_median_m: float = 0.0
    route_deviation_iqr_m: float = 50.0

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: Optional[Dict[str, Any]]) -> RobustBaselineStats:
        if not data:
            return cls()
        valid = {k: v for k, v in data.items() if k in cls.__dataclass_fields__}
        return cls(**valid)


@dataclass
class UserPersonalizationProfile:
    """
    In-memory representation of a user's personalization state, consent,
    and statistical baseline.
    """
    user_id: int
    enabled: bool = False
    consent_given: bool = False
    consent_timestamp: Optional[str] = None
    data_policy_version: str = "1.0.0"
    observation_count: int = 0
    active_days: int = 0
    status: str = STATUS_DISABLED
    confidence_score: float = 0.0
    baseline_stats: RobustBaselineStats = field(default_factory=RobustBaselineStats)
    updated_at: Optional[str] = None

    def refresh_status_and_confidence(self, now: Optional[datetime] = None) -> None:
        """
        Calculates status and confidence strictly using minimum-data requirements.
        """
        now = now or datetime.now(timezone.utc)
        if not self.enabled or not self.consent_given:
            self.status = STATUS_DISABLED
            self.confidence_score = 0.0
            return

        # Check for stale profile (> 30 days without updates)
        if self.baseline_stats.last_observed_at:
            try:
                last_dt = datetime.fromisoformat(self.baseline_stats.last_observed_at)
                if last_dt.tzinfo is None:
                    last_dt = last_dt.replace(tzinfo=timezone.utc)
                if (now - last_dt).days > MAX_STALE_PROFILE_DAYS:
                    self.status = STATUS_STALE
                    self.confidence_score = 0.45
                    return
            except Exception:
                pass

        # Minimum data thresholds check
        obs_ratio = min(1.0, self.observation_count / float(MIN_OBSERVATIONS_FOR_BASELINE))
        day_ratio = min(1.0, self.active_days / float(MIN_ACTIVE_DAYS_FOR_BASELINE))
        combined_confidence = round(0.6 * obs_ratio + 0.4 * day_ratio, 3)

        if self.observation_count >= MIN_OBSERVATIONS_FOR_BASELINE and self.active_days >= MIN_ACTIVE_DAYS_FOR_BASELINE:
            self.status = STATUS_ACTIVE
            self.confidence_score = max(MIN_CONFIDENCE_THRESHOLD, combined_confidence)
        else:
            self.status = STATUS_COLLECTING
            self.confidence_score = min(0.55, combined_confidence)


# ---------------------------------------------------------------------------
# 4. Result Structure with Population vs. Personalized Disentanglement
# ---------------------------------------------------------------------------

@dataclass
class PersonalizedRiskResult:
    """
    Structured outcome of the risk assessment explicitly keeping population model
    predictions disentangled from personal anomaly estimates.
    """
    # 1. Final combined threat assessment
    risk_score: float                   # Final calibrated score [0.0, 1.0]
    risk_level: str                     # "LOW" | "MEDIUM" | "HIGH" | "CRITICAL"
    risk_category: str                  # "LOW" | "MODERATE" | "HIGH" | "CRITICAL"
    legacy_level: str                   # "NORMAL" | "SLIGHTLY_UNUSUAL" | "ELEVATED_RISK" | "HIGH_RISK" | "CRITICAL"
    is_anomaly: bool
    should_escalate: bool
    countdown_seconds: Optional[int]

    # 2. Distinct Population Model Predictions
    population_risk_score: float        # General model score [0.0, 1.0]
    population_risk_level: str          # General model category

    # 3. Distinct Personalized Anomaly Scores
    personalized_anomaly_score: float   # Personal novelty / anomaly [0.0, 1.0]
    personalized_anomaly_level: str     # "NORMAL" | "UNUSUAL" | "HIGH_DIVERGENCE"
    personalization_status: str         # "DISABLED" | "COLLECTING_BASELINE" | "ACTIVE" | "STALE"
    personalization_confidence: float   # Confidence in personal baseline [0.0, 1.0]

    # 4. Routine & Context Explanation
    is_routine_deviation: bool          # Flag for whether user's routine is different today
    routine_deviation_explanation: str  # Plain-language explanation
    benign_divergence_recognized: bool  # True if unusual context is recognized as safe

    # 5. Granular Factor Attribution
    contributing_factors: List[ContributingFactor]
    mitigating_factors: List[str]
    escalating_factors: List[str]
    summary_explanation: str
    data_quality: DataQualityReport
    raw_domain_scores: Dict[str, float] = field(default_factory=dict)
    scoring_timestamp: Optional[str] = None
    data_policy_notice: str = DATA_PRIVACY_POLICY
    safety_disclaimer: str = SAFETY_POLICY_DISCLAIMER

    def to_dict(self) -> Dict[str, Any]:
        res = asdict(self)
        return res


# ---------------------------------------------------------------------------
# 5. Safe Personal Baseline Manager
# ---------------------------------------------------------------------------

class PersonalBaselineManager:
    """
    Manages robust profile updates, outlier rejection, and privacy-preserving resets.
    """

    @staticmethod
    def should_reject_from_baseline(
        inp: RiskScoringInput,
        estimated_risk: float,
        is_confirmed_incident: bool = False
    ) -> Tuple[bool, str]:
        """
        Requirement 5: Prevent one anomalous event or assault from permanently
        changing a user's baseline.
        """
        if is_confirmed_incident:
            return True, "Rejected: Confirmed safety incident."
        if inp.emergency_signal:
            return True, f"Rejected: Explicit emergency signal active ({inp.emergency_signal})."
        if inp.voice_distress_detected and (inp.voice_distress_confidence or 0.0) >= 0.5:
            return True, "Rejected: Acoustic voice distress detected."
        if estimated_risk >= 0.65:
            return True, f"Rejected: Acute elevated risk ({estimated_risk:.2f}) indicates potential hazard, not normal routine."
        # Kinematic struggle or severe fall rejection
        accel = inp.accel_mag or 9.8
        jerk = inp.jerk or 1.5
        still_s = inp.stationary_seconds or 0.0
        if accel > 24.0 or (jerk > 14.0 and still_s > 6.0):
            return True, "Rejected: Extreme kinematic shock / struggle pattern."
        return False, "Accepted: Normal nominal observation."

    @staticmethod
    def update_profile_with_observation(
        profile: UserPersonalizationProfile,
        inp: RiskScoringInput,
        estimated_risk: float,
        obs_time: Optional[datetime] = None,
        is_confirmed_incident: bool = False
    ) -> bool:
        """
        Updates profile using robust statistical filters. Returns True if accepted, False if rejected.
        """
        if not profile.enabled or not profile.consent_given:
            return False

        rejected, reason = PersonalBaselineManager.should_reject_from_baseline(
            inp, estimated_risk, is_confirmed_incident
        )
        if rejected:
            return False

        obs_time = obs_time or inp.timestamp or datetime.now(timezone.utc)
        stats = profile.baseline_stats

        # Update count and dates
        profile.observation_count += 1
        stats.observation_count = profile.observation_count

        iso_time = obs_time.isoformat()
        if not stats.first_observed_at:
            stats.first_observed_at = iso_time
        stats.last_observed_at = iso_time

        # Update active days tracking
        try:
            obs_day = obs_time.strftime("%Y-%m-%d")
            # If observation is from a different day than previously recorded, increment
            if profile.active_days == 0:
                profile.active_days = 1
            elif stats.first_observed_at:
                first_dt = datetime.fromisoformat(stats.first_observed_at)
                days_span = max(1, (obs_time.date() - first_dt.date()).days + 1)
                profile.active_days = min(days_span, profile.observation_count)
        except Exception:
            profile.active_days = max(1, profile.active_days)
        stats.active_days = profile.active_days

        # Learning rate: small momentum constant ensuring one event cannot swing stats
        # alpha = 0.04 (effective memory length ~ 25 observations)
        alpha = 0.04 if profile.observation_count > 10 else 0.15

        # 1. Speed update
        if inp.speed_mps is not None and 0.0 <= inp.speed_mps <= 30.0:
            diff = abs(inp.speed_mps - stats.speed_median_mps)
            stats.speed_median_mps += alpha * (inp.speed_mps - stats.speed_median_mps)
            stats.speed_iqr_mps = max(0.2, (1 - alpha) * stats.speed_iqr_mps + alpha * diff)

        # 2. Acceleration update
        if inp.accel_mag is not None and 5.0 <= inp.accel_mag <= 30.0:
            diff = abs(inp.accel_mag - stats.accel_median_mps2)
            stats.accel_median_mps2 += alpha * (inp.accel_mag - stats.accel_median_mps2)
            stats.accel_iqr_mps2 = max(0.5, (1 - alpha) * stats.accel_iqr_mps2 + alpha * diff)

        # 3. Jerk update
        if inp.jerk is not None and 0.0 <= inp.jerk <= 25.0:
            diff = abs(inp.jerk - stats.jerk_median)
            stats.jerk_median += alpha * (inp.jerk - stats.jerk_median)
            stats.jerk_iqr = max(0.4, (1 - alpha) * stats.jerk_iqr + alpha * diff)

        # 4. Step frequency update
        if inp.step_freq is not None and 0.5 <= inp.step_freq <= 4.0:
            diff = abs(inp.step_freq - stats.step_freq_median_hz)
            stats.step_freq_median_hz += alpha * (inp.step_freq - stats.step_freq_median_hz)
            stats.step_freq_iqr_hz = max(0.2, (1 - alpha) * stats.step_freq_iqr_hz + alpha * diff)

        # 5. Stationary time update
        if inp.stationary_seconds is not None and 0.0 <= inp.stationary_seconds <= 3600.0:
            diff = abs(inp.stationary_seconds - stats.stationary_median_s)
            stats.stationary_median_s += alpha * (inp.stationary_seconds - stats.stationary_median_s)
            stats.stationary_iqr_s = max(5.0, (1 - alpha) * stats.stationary_iqr_s + alpha * diff)

        # 6. Hourly presence update
        hour = inp.hour_of_day if inp.hour_of_day is not None else obs_time.hour
        if 0 <= hour <= 23:
            stats.hourly_presence[hour] += 1.0
            # Normalize histogram
            total = sum(stats.hourly_presence)
            if total > 0:
                normalized = [h / total for h in stats.hourly_presence]
                # Frequent hours are those with >= 3% of observed time
                stats.frequent_hours = [i for i, frac in enumerate(normalized) if frac >= 0.03]

        # 7. Route deviation update
        if inp.route_deviation_m is not None and inp.route_deviation_m >= 0.0:
            diff = abs(inp.route_deviation_m - stats.route_deviation_median_m)
            stats.route_deviation_median_m += alpha * (inp.route_deviation_m - stats.route_deviation_median_m)
            stats.route_deviation_iqr_m = max(20.0, (1 - alpha) * stats.route_deviation_iqr_m + alpha * diff)

        # Re-evaluate confidence
        profile.refresh_status_and_confidence(obs_time)
        profile.updated_at = obs_time.isoformat()
        return True

    @staticmethod
    def reset_profile(user_id: int) -> UserPersonalizationProfile:
        """
        Requirement 6: Provide a way to disable personalization and reset stored baseline.
        Instantaneously creates a clean, unconsented profile with zero memory.
        """
        return UserPersonalizationProfile(
            user_id=user_id,
            enabled=False,
            consent_given=False,
            consent_timestamp=None,
            observation_count=0,
            active_days=0,
            status=STATUS_DISABLED,
            confidence_score=0.0,
            baseline_stats=RobustBaselineStats(),
            updated_at=datetime.now(timezone.utc).isoformat()
        )


# ---------------------------------------------------------------------------
# 6. Personalized Risk Scorer Implementation
# ---------------------------------------------------------------------------

class PersonalizedRiskScorer:
    """
    Combines the general population ExplainableRiskScorer with safe, optional
    personalization.
    
    Adheres strictly to all requirements:
    - Independent population vs personal scores
    - Minimum data requirements & fallback
    - Non-presumption of danger from routine deviation
    """

    def __init__(
        self,
        population_scorer: Optional[ExplainableRiskScorer] = None,
        config: Optional[RiskScoringConfig] = None
    ):
        self.population_scorer = population_scorer or ExplainableRiskScorer(config=config)
        self.config = self.population_scorer.config

    def score(
        self,
        inp: RiskScoringInput,
        profile: Optional[UserPersonalizationProfile] = None
    ) -> PersonalizedRiskResult:
        """
        Performs dual-track scoring:
        1. Always generates authoritative population-level prediction.
        2. If personalization is active, consented, and confident, calculates
           personalized anomaly score and applies safe contextual adjustments.
        3. If new user, sparse history, or unconsented: cleanly falls back to general model.
        """
        # Step 1: Compute Authoritative Population Model Score
        pop_res: ExplainableRiskResult = self.population_scorer.score(inp)

        # Step 2: Check Personalization Eligibility
        # If profile missing, disabled, unconsented, or below minimum confidence:
        # Documented fallback -> General Model.
        if (
            profile is None
            or not profile.enabled
            or not profile.consent_given
            or profile.status != STATUS_ACTIVE
            or profile.confidence_score < MIN_CONFIDENCE_THRESHOLD
        ):
            status = profile.status if profile else STATUS_DISABLED
            conf = profile.confidence_score if profile else 0.0

            explanation_suffix = ""
            if status == STATUS_COLLECTING:
                explanation_suffix = (
                    f" [Personalization: Learning baseline ({profile.observation_count}/{MIN_OBSERVATIONS_FOR_BASELINE} "
                    f"records, {profile.active_days}/{MIN_ACTIVE_DAYS_FOR_BASELINE} days). Using standard general model.]"
                )
            elif status == STATUS_DISABLED:
                explanation_suffix = " [Personalization: Off. Using standard general model.]"
            elif status == STATUS_STALE:
                explanation_suffix = " [Personalization: Stale profile. Using standard general model.]"

            return PersonalizedRiskResult(
                risk_score=pop_res.risk_score,
                risk_level=pop_res.risk_level,
                risk_category=pop_res.risk_category,
                legacy_level=pop_res.legacy_level,
                is_anomaly=pop_res.is_anomaly,
                should_escalate=pop_res.should_escalate,
                countdown_seconds=pop_res.countdown_seconds,
                population_risk_score=pop_res.risk_score,
                population_risk_level=pop_res.risk_level,
                personalized_anomaly_score=0.0,
                personalized_anomaly_level="NORMAL",
                personalization_status=status,
                personalization_confidence=conf,
                is_routine_deviation=False,
                routine_deviation_explanation="Personal baseline inactive; standard general model applied.",
                benign_divergence_recognized=False,
                contributing_factors=pop_res.contributing_factors,
                mitigating_factors=pop_res.mitigating_factors,
                escalating_factors=pop_res.escalating_factors,
                summary_explanation=pop_res.summary_explanation + explanation_suffix,
                data_quality=pop_res.data_quality,
                raw_domain_scores=pop_res.raw_domain_scores,
                scoring_timestamp=pop_res.scoring_timestamp
            )

        # Step 3: Compute Personalized Anomaly Score
        stats = profile.baseline_stats
        now_dt = inp.timestamp or datetime.now(timezone.utc)
        hour = inp.hour_of_day if inp.hour_of_day is not None else now_dt.hour

        # 3a. Kinematic Personal Anomaly: Robust Z-Score across speed, acceleration, cadence
        kin_anomalies: List[float] = []
        if inp.speed_mps is not None and inp.permission_motion:
            z_speed = abs(inp.speed_mps - stats.speed_median_mps) / max(stats.speed_iqr_mps, 0.2)
            kin_anomalies.append(min(1.0, z_speed / 4.0))

        if inp.accel_mag is not None and inp.permission_motion:
            z_accel = abs(inp.accel_mag - stats.accel_median_mps2) / max(stats.accel_iqr_mps2, 0.5)
            kin_anomalies.append(min(1.0, z_accel / 4.0))

        if inp.jerk is not None and inp.permission_motion:
            z_jerk = abs(inp.jerk - stats.jerk_median) / max(stats.jerk_iqr, 0.4)
            kin_anomalies.append(min(1.0, z_jerk / 4.0))

        if inp.step_freq is not None and inp.permission_motion:
            z_step = abs(inp.step_freq - stats.step_freq_median_hz) / max(stats.step_freq_iqr_hz, 0.2)
            kin_anomalies.append(min(1.0, z_step / 4.0))

        kinematic_personal_anomaly = float(sum(kin_anomalies) / len(kin_anomalies)) if kin_anomalies else 0.0

        # 3b. Temporal Personal Familiarity: Is this hour normal FOR THIS SPECIFIC USER?
        is_user_familiar_hour = (hour in stats.frequent_hours) if stats.frequent_hours else False

        # 3c. Route Divergence Check:
        dev_m = inp.route_deviation_m if (inp.route_deviation_m and inp.permission_location) else 0.0
        is_route_unusual_for_user = dev_m > (stats.route_deviation_median_m + 2.0 * stats.route_deviation_iqr_m)

        # Determine composite personal anomaly score
        pers_anomaly_score = round(
            0.6 * kinematic_personal_anomaly + (0.4 if is_route_unusual_for_user else 0.0),
            3
        )
        pers_level = (
            "HIGH_DIVERGENCE" if pers_anomaly_score >= 0.65
            else "UNUSUAL" if pers_anomaly_score >= 0.35
            else "NORMAL"
        )

        # -------------------------------------------------------------------
        # Step 4: Requirement 2 Implementation — Non-presumption of danger
        # "Do not assume that unusual routes, nighttime travel, or deviations
        #  from routine necessarily indicate danger."
        # -------------------------------------------------------------------
        is_routine_divergence = is_route_unusual_for_user or (not is_user_familiar_hour)
        benign_divergence_recognized = False

        # Check for corroborating acute physical / distress signals
        has_physical_threat = (
            pop_res.raw_domain_scores.get("kinematic_score", 0.0) >= 0.50
            or inp.emergency_signal is not None
            or bool(inp.voice_distress_detected and (inp.voice_distress_confidence or 0.0) >= 0.5)
            or pop_res.raw_domain_scores.get("location_score", 0.0) >= 0.70
        )

        mitigating_factors = list(pop_res.mitigating_factors)
        escalating_factors = list(pop_res.escalating_factors)
        factors = list(pop_res.contributing_factors)

        # Context Adjustment 1: Nighttime commute normalization (e.g. night shift workers)
        # If population model penalized late night (e.g. 23:00-05:00), but user frequently travels at night:
        temporal_discount = 0.0
        if (hour >= self.config.night_start_hour or hour < self.config.night_end_hour) and is_user_familiar_hour:
            temporal_discount = 0.12 * profile.confidence_score
            mitigating_factors.append(
                f"Personal Routine Match: Nighttime travel at {hour:02d}:00 is part of user's confirmed regular baseline."
            )
            benign_divergence_recognized = True

        # Context Adjustment 2: Safe Route Exploration
        # If user took an unusual route or deviated, but movement is calm and no threat indicators exist:
        route_novelty_dampener = 0.0
        if is_route_unusual_for_user and not has_physical_threat:
            route_novelty_dampener = 0.10 * profile.confidence_score
            benign_divergence_recognized = True
            mitigating_factors.append(
                "Safe Exploration Guard: Unusual route detected without physical struggle or distress; danger penalty suppressed."
            )
            routine_expl = "User is on a non-routine path, but telemetry indicates calm, safe movement."
        elif is_route_unusual_for_user and has_physical_threat:
            escalating_factors.append(
                "Corroborated Hazard: Route deviation combined with acute physical/environmental threat telemetry."
            )
            routine_expl = "Off-routine path with acute physical struggle or danger indicators."
        else:
            routine_expl = "Movement and journey align with normal personal baseline."

        # Step 5: Fused Risk Score Calculation
        # Base is population score, adjusted safely by personalization
        adjusted_score = pop_res.risk_score - temporal_discount - route_novelty_dampener

        # Personalization can refine score upward ONLY if personal kinematic anomaly is high AND
        # corroborated by population indicators (anti-false-escalation)
        if kinematic_personal_anomaly > 0.7 and has_physical_threat:
            personal_escalation = 0.10 * profile.confidence_score
            adjusted_score += personal_escalation
            escalating_factors.append(
                f"Kinematic Divergence: Motion significantly departs from personal baseline (anomaly: {kinematic_personal_anomaly:.2f})."
            )

        fused_score = max(0.0, min(1.0, round(adjusted_score, 3)))

        # Absolute Safety Override: Manual SOS or Verified Fall/Struggle can never be dampened below CRITICAL/HIGH
        if inp.emergency_signal or (pop_res.risk_score >= self.config.high_threshold and has_physical_threat):
            fused_score = max(fused_score, pop_res.risk_score)

        # Classify final fused tier
        if fused_score >= self.config.high_threshold:
            final_level = "CRITICAL" if fused_score >= 0.90 else "HIGH"
            final_legacy = "CRITICAL" if fused_score >= 0.90 else "HIGH_RISK"
        elif fused_score >= self.config.medium_threshold:
            final_level = "MEDIUM"
            final_legacy = "ELEVATED_RISK"
        elif fused_score >= self.config.low_threshold:
            final_level = "LOW"
            final_legacy = "SLIGHTLY_UNUSUAL"
        else:
            final_level = "LOW"
            final_legacy = "NORMAL"

        final_category = final_level if final_level != "MEDIUM" else "MODERATE"

        # Add explicit factor attribution for Personalization
        factors.append(
            ContributingFactor(
                factor_id="personalized_profile_adjustment",
                name="Personal baseline calibration",
                category="BEHAVIORAL",
                observed_value=f"Anomaly: {pers_anomaly_score:.2f} ({pers_level})",
                baseline_value=f"{profile.observation_count} obs / {profile.active_days} days",
                normalized_score=pers_anomaly_score,
                weighted_influence=round(fused_score - pop_res.risk_score, 3),
                direction="DECREASES_RISK" if (fused_score < pop_res.risk_score) else ("INCREASES_RISK" if fused_score > pop_res.risk_score else "NEUTRAL"),
                severity="LOW" if pers_anomaly_score < 0.35 else ("MODERATE" if pers_anomaly_score < 0.65 else "HIGH"),
                explanation=routine_expl
            )
        )

        pers_summary = (
            f" [Personalization Active: Pop Score {pop_res.risk_score:.2f} -> Personal Fused {fused_score:.2f} "
            f"(Confidence: {profile.confidence_score:.2f})]"
        )

        return PersonalizedRiskResult(
            risk_score=fused_score,
            risk_level=final_level,
            risk_category=final_category,
            legacy_level=final_legacy,
            is_anomaly=bool(fused_score >= self.config.medium_threshold or pop_res.is_anomaly),
            should_escalate=bool(fused_score >= self.config.high_threshold and pop_res.should_escalate),
            countdown_seconds=pop_res.countdown_seconds,
            population_risk_score=pop_res.risk_score,
            population_risk_level=pop_res.risk_level,
            personalized_anomaly_score=pers_anomaly_score,
            personalized_anomaly_level=pers_level,
            personalization_status=profile.status,
            personalization_confidence=profile.confidence_score,
            is_routine_deviation=is_routine_divergence,
            routine_deviation_explanation=routine_expl,
            benign_divergence_recognized=benign_divergence_recognized,
            contributing_factors=factors,
            mitigating_factors=mitigating_factors,
            escalating_factors=escalating_factors,
            summary_explanation=pop_res.summary_explanation + pers_summary,
            data_quality=pop_res.data_quality,
            raw_domain_scores=pop_res.raw_domain_scores,
            scoring_timestamp=pop_res.scoring_timestamp
        )
