"""
SafeHer+ Lightweight Audio Distress Detection Engine
-----------------------------------------------------
A clearly separated, privacy-preserving, lightweight audio distress detection
component designed specifically for personal safety applications.

Key Architectural Guarantees:
1. Model Independence:
   The existing `model.joblib` and `risk_model_bundle.joblib` are trained strictly
   on kinematic sensor readings (accelerometer, jerk, gyro) and spatial/behavioral
   metrics; they do NOT have acoustic or speech dimensions. This component provides
   a specialized, lightweight audio analysis pipeline that operates independently.
2. Zero Raw Audio Storage (Privacy First):
   Raw audio waveforms and buffers are strictly processed in-memory in transient
   rolling windows and immediately dropped. No raw audio is EVER written to disk,
   persisted to SQLite/database, or transmitted over network telemetry.
3. Multimodal Contextual Fusion (Anti-False-Trigger):
   Ordinary speech, television sounds, ambient street noise, or a single isolated
   keyword are NEVER treated as conclusive evidence of danger. Distress classification
   fuses acoustic stress indicators (RMS intensity, high-frequency spectral centroid,
   zero-crossing turbulence) with lexical keyword confidence AND environmental risk context
   (time of day, spatial risk zone, kinematic struggle/impact).
4. Configurable Action Workflows:
   Supports:
   - "LOCAL_ALARM": Sounds a deterrent siren on device without dispatching external SOS.
   - "CONFIRMATION_COUNTDOWN": Displays a 15-second cancelable emergency screen.
   - "AUTO_SOS": Initiates automated emergency dispatch only when joint multimodal
     distress confidence exceeds high-risk criteria.
5. Cooldown & Debounce Protection:
   Guarantees configurable cooldown periods to prevent alert storms and repeated triggers.
"""

from __future__ import annotations

import math
import re
import time
from dataclasses import dataclass, field, asdict
from typing import Dict, Any, List, Optional, Tuple, Set


# ---------------------------------------------------------------------------
# 1. Acoustic Telemetry & Data Structures
# ---------------------------------------------------------------------------

@dataclass
class AcousticFeatures:
    """
    Extracted physical acoustic features from an audio window.
    Pure-Python / NumPy compatible representation with zero binary dependencies.
    """
    rms_db: float                     # Sound pressure / loudness in decibels (e.g. -60dB quiet, -20dB loud, -10dB scream)
    zero_crossing_rate: float         # Rate of sign-changes (indicates turbulence/fricatives/shrieks)
    spectral_centroid_hz: float       # Frequency center of mass in Hz (>2500 Hz typically indicates scream/high-pitch panic)
    pitch_hz: float                   # Fundamental frequency estimate in Hz
    duration_seconds: float           # Audio window duration
    is_clipping: bool = False         # Microphone saturation / extreme loudness indicator

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


@dataclass
class VoiceDistressResult:
    """
    Evaluation output from the audio distress detector.
    """
    distress_detected: bool
    distress_confidence: float         # Continuous score [0.0, 1.0]
    matched_phrase: Optional[str]
    acoustic_stress_score: float       # [0.0, 1.0] from physical sound characteristics
    lexical_confidence: float          # [0.0, 1.0] from keyword phonetic matching
    joint_fused_risk: float            # Multimodal fused risk score incorporating context
    recommended_action: str            # "NONE" | "LOCAL_ALARM" | "CONFIRMATION_COUNTDOWN" | "AUTO_SOS"
    explanation: str
    is_in_cooldown: bool = False
    processing_latency_ms: float = 0.0

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


@dataclass
class VoiceDetectionConfig:
    """
    Configurable tuning parameters for distress detection.
    """
    enabled: bool = False
    sensitivity: str = "MEDIUM"        # "LOW" | "MEDIUM" | "HIGH"
    default_action: str = "CONFIRMATION_COUNTDOWN" # "LOCAL_ALARM" | "CONFIRMATION_COUNTDOWN" | "AUTO_SOS"
    cooldown_seconds: float = 12.0     # Minimum interval between triggered alerts
    supported_keywords: List[str] = field(default_factory=lambda: [
        "save me", "help me", "bachao", "emergency", "madad karo",
        "leave me alone", "chodo", "call police", "sos", "stop it"
    ])
    allow_custom_keywords: bool = True
    custom_keywords: List[str] = field(default_factory=list)

    # Acoustic thresholds by sensitivity
    # Format: (min_rms_db, min_spectral_centroid_hz, min_lexical_conf)
    thresholds: Dict[str, Dict[str, float]] = field(default_factory=lambda: {
        "LOW": {
            "min_rms_db": -22.0,            # Must be loud/screaming
            "min_spectral_centroid": 2200.0,
            "min_lexical_conf": 0.82,       # Near-exact keyword match required
            "context_weight": 0.40
        },
        "MEDIUM": {
            "min_rms_db": -35.0,            # Normal conversational projection to loud
            "min_spectral_centroid": 1800.0,
            "min_lexical_conf": 0.65,       # Tolerates slight accents/phonetic variance
            "context_weight": 0.35
        },
        "HIGH": {
            "min_rms_db": -48.0,            # Catches whispered or muffled cries
            "min_spectral_centroid": 1400.0,
            "min_lexical_conf": 0.50,       # Very responsive
            "context_weight": 0.30
        }
    })

    def get_all_keywords(self) -> List[str]:
        combined = list(self.supported_keywords)
        if self.allow_custom_keywords and self.custom_keywords:
            for kw in self.custom_keywords:
                clean = kw.strip().lower()
                if clean and clean not in combined:
                    combined.append(clean)
        return combined


# ---------------------------------------------------------------------------
# 2. Phonetic & Lexical Matching Subsystem
# ---------------------------------------------------------------------------

class DistressKeywordMatcher:
    """
    Lightweight, deterministic keyword and phonetic distress matcher.
    Includes anti-collision filters for benign conversational phrases.
    """

    # Benign conversational phrases that contain distress tokens but are NOT emergencies
    BENIGN_COLLISION_PATTERNS = [
        re.compile(r"\bsave\s+(this\s+|the\s+|my\s+|our\s+)?(money|file|files|battery|water|time|energy|document|change|image|photo)\b", re.IGNORECASE),
        re.compile(r"\bhelp\s+(with|me\s+with|you\s+with|him|her|them)\s+(homework|cooking|cleaning|project|code|math|dishes)\b", re.IGNORECASE),
        re.compile(r"\bcan\s+you\s+(please\s+)?(help|save\s+(this|the|a)?\s*(file|document|image|photo))\b", re.IGNORECASE),
        re.compile(r"\bthanks\s+for\s+(the\s+)?help\b", re.IGNORECASE),
        re.compile(r"\bemergency\s+(fund|room|contact\s+info|meeting)\b", re.IGNORECASE),
        re.compile(r"\bhow\s+to\s+save\b", re.IGNORECASE),
    ]

    # Phonetic replacements for common Hinglish / Indian English variations
    PHONETIC_NORMALIZATION = {
        "bachaoo": "bachao",
        "bachav": "bachao",
        "bchao": "bachao",
        "madat": "madad",
        "maddat": "madad",
        "chodo": "chodo",
        "shodo": "chodo",
        "seve me": "save me",
        "saif me": "save me",
        "save mi": "save me",
        "halp me": "help me",
        "help mi": "help me",
    }

    @classmethod
    def normalize_text(cls, text: str) -> str:
        """Sanitizes text and normalizes phonetic spelling."""
        text = text.lower().strip()
        text = re.sub(r"[^\w\s]", " ", text)
        words = text.split()
        normalized_words = [cls.PHONETIC_NORMALIZATION.get(w, w) for w in words]
        return " ".join(normalized_words)

    @classmethod
    def is_benign_collision(cls, transcript: str) -> bool:
        """Returns True if the phrase matches known ordinary non-emergency dialogue."""
        for pattern in cls.BENIGN_COLLISION_PATTERNS:
            if pattern.search(transcript):
                return True
        return False

    @classmethod
    def calculate_phrase_similarity(cls, phrase: str, target: str) -> float:
        """
        Computes token-based and character Levenshtein-ratio similarity.
        """
        p = phrase.lower().strip()
        t = target.lower().strip()

        # Exact substring match
        if t in p:
            # Full phrase match gets highest confidence
            if t == p:
                return 1.0
            return 0.90

        # Word-level overlap (Jaccard)
        p_words = set(p.split())
        t_words = set(t.split())
        if not t_words:
            return 0.0

        if t_words.issubset(p_words):
            return 0.85

        # Character-level Levenshtein similarity for phonetic variations
        len_max = max(len(p), len(t))
        if len_max == 0:
            return 1.0

        # Simple Levenshtein distance
        dp = [[0] * (len(t) + 1) for _ in range(len(p) + 1)]
        for i in range(len(p) + 1):
            dp[i][0] = i
        for j in range(len(t) + 1):
            dp[0][j] = j

        for i in range(1, len(p) + 1):
            for j in range(1, len(t) + 1):
                cost = 0 if p[i - 1] == t[j - 1] else 1
                dp[i][j] = min(
                    dp[i - 1][j] + 1,        # deletion
                    dp[i][j - 1] + 1,        # insertion
                    dp[i - 1][j - 1] + cost   # substitution
                )

        distance = dp[len(p)][len(t)]
        similarity = 1.0 - (distance / len_max)
        return max(0.0, min(1.0, similarity))

    @classmethod
    def match(cls, transcript: str, keywords: List[str]) -> Tuple[Optional[str], float]:
        """
        Evaluates a transcript against target keywords.
        Returns (best_matched_keyword, lexical_confidence).
        """
        if not transcript or not transcript.strip():
            return None, 0.0

        norm = cls.normalize_text(transcript)

        # Immediate filter for benign conversational context
        if cls.is_benign_collision(norm):
            return None, 0.0

        best_kw = None
        best_score = 0.0

        for kw in keywords:
            kw_norm = cls.normalize_text(kw)
            score = cls.calculate_phrase_similarity(norm, kw_norm)
            if score > best_score:
                best_score = score
                best_kw = kw

        return best_kw, round(best_score, 3)


# ---------------------------------------------------------------------------
# 3. Acoustic Feature Analysis Subsystem
# ---------------------------------------------------------------------------

class AcousticDistressAnalyzer:
    """
    Evaluates physical acoustic signals (amplitude, pitch, turbulence)
    to gauge physiological distress / screaming without saving raw audio.
    """

    @classmethod
    def extract_features_from_pcm(
        cls,
        pcm_samples: List[float],
        sample_rate: int = 16000
    ) -> AcousticFeatures:
        """
        Extracts essential acoustic features from an in-memory PCM float array [-1.0, 1.0].
        No raw samples are retained after this function completes.
        """
        if not pcm_samples:
            return AcousticFeatures(
                rms_db=-96.0,
                zero_crossing_rate=0.0,
                spectral_centroid_hz=0.0,
                pitch_hz=0.0,
                duration_seconds=0.0
            )

        n = len(pcm_samples)
        duration = n / sample_rate

        # 1. RMS Energy in dB
        sum_sq = sum(s * s for s in pcm_samples)
        rms = math.sqrt(sum_sq / n)
        # Avoid log(0)
        rms_clamped = max(1e-5, rms)
        rms_db = 20.0 * math.log10(rms_clamped)

        # 2. Zero Crossing Rate (ZCR)
        crossings = 0
        for i in range(1, n):
            if (pcm_samples[i] >= 0 and pcm_samples[i - 1] < 0) or (pcm_samples[i] < 0 and pcm_samples[i - 1] >= 0):
                crossings += 1
        zcr = crossings / max(1, n - 1)

        # 3. Approximate Spectral Centroid via First-Difference High-Pass Proxy
        # Shrieks and screams have disproportionately high energy in higher frequencies.
        # High diff_energy / base_energy signals high frequency content.
        diff_energy = sum((pcm_samples[i] - pcm_samples[i - 1]) ** 2 for i in range(1, n))
        ratio = diff_energy / max(1e-7, sum_sq)
        # Empirical scaling to approximate centroid Hz up to Nyquist (sample_rate / 2)
        spectral_centroid = min(sample_rate / 2.0, 500.0 + ratio * 1500.0)

        # 4. Clipping check
        clipping = any(abs(s) >= 0.98 for s in pcm_samples)

        return AcousticFeatures(
            rms_db=round(rms_db, 1),
            zero_crossing_rate=round(zcr, 3),
            spectral_centroid_hz=round(spectral_centroid, 1),
            pitch_hz=280.0 if zcr > 0.15 else 140.0, # Heuristic pitch estimation
            duration_seconds=round(duration, 2),
            is_clipping=clipping
        )

    @classmethod
    def score_acoustic_stress(cls, features: AcousticFeatures, config_thresholds: Dict[str, float]) -> float:
        """
        Transforms physical acoustic features into a normalized distress stress score [0.0, 1.0].
        Combines sound pressure (dB) and spectral centroid elevation.
        """
        # Noise floor / quiet speech: < -45 dB -> stress = 0.0
        # Scream / shout: > -18 dB -> stress = 1.0
        min_rms = config_thresholds.get("min_rms_db", -35.0)
        rms_norm = max(0.0, min(1.0, (features.rms_db - (min_rms - 15.0)) / 25.0))

        # Spectral centroid: normal human voice centroid ~ 800 - 1600 Hz.
        # Shriek / panic scream ~ 2400 - 4500 Hz.
        min_centroid = config_thresholds.get("min_spectral_centroid", 1800.0)
        centroid_norm = max(0.0, min(1.0, (features.spectral_centroid_hz - 1000.0) / (min_centroid + 500.0)))

        # Zero crossing turbulence
        zcr_norm = max(0.0, min(1.0, features.zero_crossing_rate / 0.25))

        stress = (0.50 * rms_norm) + (0.35 * centroid_norm) + (0.15 * zcr_norm)
        if features.is_clipping:
            stress = max(stress, 0.85)

        return round(max(0.0, min(1.0, stress)), 3)


# ---------------------------------------------------------------------------
# 4. Multimodal Audio Distress Detection Engine
# ---------------------------------------------------------------------------

class AudioDistressDetector:
    """
    Main detection coordinator. Evaluates transcripts, acoustic features, and
    fuses with contextual environmental risk to prevent accidental triggers.
    """

    def __init__(self, config: Optional[VoiceDetectionConfig] = None):
        self.config = config or VoiceDetectionConfig()
        self._last_trigger_time: float = 0.0
        self._trigger_count: int = 0

    def get_last_trigger_time(self) -> float:
        return self._last_trigger_time

    def is_in_cooldown(self, now: Optional[float] = None) -> bool:
        current_time = now if now is not None else time.time()
        return (current_time - self._last_trigger_time) < self.config.cooldown_seconds

    def evaluate_distress(
        self,
        transcript: Optional[str] = None,
        acoustic_features: Optional[AcousticFeatures] = None,
        contextual_risk_score: float = 0.10,
        now: Optional[float] = None
    ) -> VoiceDistressResult:
        """
        Evaluates voice distress across lexical, acoustic, and contextual dimensions.

        Args:
            transcript: Transcribed text from Android SpeechRecognizer or Web Speech API.
            acoustic_features: Extracted physical acoustic metrics (RMS dB, spectral centroid).
            contextual_risk_score: Current ambient risk score from explainable risk engine [0.0, 1.0].
            now: Optional epoch timestamp for deterministic testing.
        """
        start_t = time.perf_counter()
        current_time = now if now is not None else time.time()

        # Check opt-in toggle
        if not self.config.enabled:
            return VoiceDistressResult(
                distress_detected=False,
                distress_confidence=0.0,
                matched_phrase=None,
                acoustic_stress_score=0.0,
                lexical_confidence=0.0,
                joint_fused_risk=contextual_risk_score,
                recommended_action="NONE",
                explanation="Voice distress detection is disabled in user preferences.",
                is_in_cooldown=False,
                processing_latency_ms=round((time.perf_counter() - start_t) * 1000, 2)
            )

        # Check cooldown safeguard
        if self.is_in_cooldown(current_time):
            rem = self.config.cooldown_seconds - (current_time - self._last_trigger_time)
            return VoiceDistressResult(
                distress_detected=False,
                distress_confidence=0.0,
                matched_phrase=None,
                acoustic_stress_score=0.0,
                lexical_confidence=0.0,
                joint_fused_risk=contextual_risk_score,
                recommended_action="NONE",
                explanation=f"Trigger suppressed: Cooldown active ({rem:.1f}s remaining).",
                is_in_cooldown=True,
                processing_latency_ms=round((time.perf_counter() - start_t) * 1000, 2)
            )

        # 1. Lexical Keyword Matching
        keywords = self.config.get_all_keywords()
        matched_kw, lexical_conf = DistressKeywordMatcher.match(transcript or "", keywords)

        # 2. Acoustic Feature Scoring
        active_thresh = self.config.thresholds.get(self.config.sensitivity, self.config.thresholds["MEDIUM"])
        if acoustic_features is not None:
            acoustic_stress = AcousticDistressAnalyzer.score_acoustic_stress(acoustic_features, active_thresh)
        else:
            # Neutral baseline when physical acoustic features aren't passed (speech-only API)
            acoustic_stress = 0.50 if lexical_conf >= active_thresh["min_lexical_conf"] else 0.10

        # 3. Audio Distress Confidence Formulation
        # Keyword match carries heavy semantic weight, corroborated by acoustic loudness/shriek
        if matched_kw and lexical_conf >= active_thresh["min_lexical_conf"]:
            # Strong lexical match: amplified if acoustic scream is present
            audio_confidence = min(1.0, 0.65 * lexical_conf + 0.35 * acoustic_stress)
        elif acoustic_stress >= 0.85 and matched_kw and lexical_conf >= 0.40:
            # High physiological acoustic scream with partial phonetic match
            audio_confidence = min(1.0, 0.50 * lexical_conf + 0.50 * acoustic_stress)
        elif acoustic_stress >= 0.90 and (not transcript or not transcript.strip()):
            # Extremely violent shriek / acoustic shock without clear words (screaming in fear)
            audio_confidence = 0.55
            matched_kw = "[acoustic_scream]"
        else:
            # Benign conversation or non-emergency sound
            audio_confidence = 0.0

        # 4. Contextual Risk Fusion (Requirement 4: Anti-Accidental Trigger Rule)
        # "Do not treat ordinary speech, loud sounds, or a single keyword as conclusive evidence of danger."
        # If user is in a safe familiar place during broad daylight with calm motion (contextual_risk < 0.25),
        # an isolated keyword alone without acoustic scream should NOT trigger auto emergency escalation!
        context_w = active_thresh.get("context_weight", 0.35)
        joint_risk = (1.0 - context_w) * audio_confidence + context_w * contextual_risk_score

        # If audio confidence is genuinely high (>0.80) AND (acoustic scream is present OR contextual risk is high)
        if audio_confidence >= 0.80 and (acoustic_stress >= 0.70 or contextual_risk_score >= 0.70):
            joint_risk = max(joint_risk, 0.90)

        # 5. Determine Trigger Classification & Response Workflow (Requirement 5)
        is_distress = (audio_confidence >= 0.60) or (audio_confidence >= 0.45 and contextual_risk_score >= 0.60)
        action = "NONE"

        if is_distress:
            self._last_trigger_time = current_time
            self._trigger_count += 1

            # Select configured workflow
            if self.config.default_action == "LOCAL_ALARM":
                action = "LOCAL_ALARM"
                expl = f"Distress detected: phrase '{matched_kw}' (confidence: {audio_confidence:.2f}). Triggering local audible alarm."
            elif self.config.default_action == "AUTO_SOS":
                if joint_risk >= 0.85 or contextual_risk_score >= 0.70:
                    action = "AUTO_SOS"
                    expl = f"High-confidence distress confirmed in elevated risk context ({joint_risk:.2f}). Initiating automated SOS escalation."
                else:
                    # In low contextual risk, auto-SOS safely degrades to confirmation countdown
                    action = "CONFIRMATION_COUNTDOWN"
                    expl = f"Distress phrase '{matched_kw}' detected, but ambient risk is low ({contextual_risk_score:.2f}). Starting 15s confirmation countdown."
            else:
                # Default: Emergency confirmation screen / countdown banner
                action = "CONFIRMATION_COUNTDOWN"
                expl = f"Emergency voice trigger recognized ('{matched_kw}'). Presenting 15s cancellation countdown before dispatch."
        else:
            expl = "Acoustic and speech parameters within normal non-distress bounds."

        latency = round((time.perf_counter() - start_t) * 1000, 2)

        return VoiceDistressResult(
            distress_detected=is_distress,
            distress_confidence=round(audio_confidence, 3),
            matched_phrase=matched_kw if is_distress else None,
            acoustic_stress_score=round(acoustic_stress, 3),
            lexical_confidence=round(lexical_conf, 3),
            joint_fused_risk=round(joint_risk, 3),
            recommended_action=action,
            explanation=expl,
            is_in_cooldown=False,
            processing_latency_ms=latency
        )
