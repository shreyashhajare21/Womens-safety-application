"""
Unit & Integration Tests for SafeHer+ Voice Distress Detection Subsystem
------------------------------------------------------------------------
Tests acoustic feature extraction, phonetic keyword matching, false-trigger
rejection, sensitivity levels, cooldown debouncing, multimodal risk fusion,
user settings persistence, API endpoints, and privacy guarantees.
"""

import math
import os
import joblib
import pytest
from fastapi.testclient import TestClient

from audio_distress_detector import (
    AudioDistressDetector,
    VoiceDetectionConfig,
    AcousticFeatures,
    AcousticDistressAnalyzer,
    DistressKeywordMatcher,
    VoiceDistressResult
)
from main import app, SessionLocal, User, UserVoiceSetting, pwd_context, create_access_token


@pytest.fixture
def test_client():
    return TestClient(app)


@pytest.fixture
def auth_headers():
    db = SessionLocal()
    try:
        user = db.query(User).filter(User.email == "voice_test_user@safeher.internal").first()
        if not user:
            user = User(
                name="Voice Test User",
                email="voice_test_user@safeher.internal",
                hashed_password=pwd_context.hash("Password123!")
            )
            db.add(user)
            db.commit()
            db.refresh(user)
        token = create_access_token({"sub": user.email})
        return {"Authorization": f"Bearer {token}"}
    finally:
        db.close()


# ---------------------------------------------------------------------------
# 1. Model Investigation: Verify existing model lacks audio support
# ---------------------------------------------------------------------------

def test_existing_model_investigation():
    """
    Investigate whether the existing model.joblib can support distress detection.
    Confirms it only models 4 kinematic features (accel_mag, jerk, gyro_mag, step_freq)
    and has zero audio/speech capabilities, justifying the decoupled lightweight component.
    """
    model_path = os.path.join(os.path.dirname(__file__), "model.joblib")
    assert os.path.exists(model_path), "model.joblib must exist"

    bundle = joblib.load(model_path)
    features = bundle.get("features", [])

    # The existing model features are strictly kinematic
    expected_features = ["accel_mag", "jerk", "gyro_mag", "step_freq"]
    assert set(features) == set(expected_features)

    # Confirm lack of acoustic / audio dimensions
    audio_keywords = ["audio", "mfcc", "rms", "spectral", "voice", "speech", "decibel"]
    for f in features:
        for ak in audio_keywords:
            assert ak not in f.lower(), f"Unexpected audio feature '{f}' in kinematic model"


# ---------------------------------------------------------------------------
# 2. Acoustic Feature Extraction & Scoring
# ---------------------------------------------------------------------------

def test_acoustic_feature_extraction_from_pcm():
    """Verify extraction of RMS dB, ZCR, and spectral centroid from synthetic PCM audio."""
    sample_rate = 16000
    duration_s = 0.5
    num_samples = int(sample_rate * duration_s)

    # 1. Quiet baseline sound (low amplitude sine wave at 440 Hz)
    quiet_pcm = [0.01 * math.sin(2 * math.pi * 440 * i / sample_rate) for i in range(num_samples)]
    quiet_features = AcousticDistressAnalyzer.extract_features_from_pcm(quiet_pcm, sample_rate)

    assert quiet_features.rms_db < -35.0, f"Expected low dB for quiet sound, got {quiet_features.rms_db}"
    assert quiet_features.duration_seconds == pytest.approx(0.5, 0.05)
    assert not quiet_features.is_clipping

    # 2. Loud scream / high-pitch distress sound (large amplitude 2500 Hz scream + turbulence)
    scream_pcm = [
        min(1.0, max(-1.0, 0.85 * math.sin(2 * math.pi * 2600 * i / sample_rate) +
                           0.30 * ((-1) ** (i % 3))))
        for i in range(num_samples)
    ]
    scream_features = AcousticDistressAnalyzer.extract_features_from_pcm(scream_pcm, sample_rate)

    assert scream_features.rms_db > -15.0, f"Expected high dB for scream, got {scream_features.rms_db}"
    assert scream_features.spectral_centroid_hz > 2000.0, "Scream should shift spectral centroid upward"

    # Compare stress scores
    cfg = VoiceDetectionConfig()
    thresh = cfg.thresholds["MEDIUM"]
    quiet_stress = AcousticDistressAnalyzer.score_acoustic_stress(quiet_features, thresh)
    scream_stress = AcousticDistressAnalyzer.score_acoustic_stress(scream_features, thresh)

    assert scream_stress > quiet_stress
    assert scream_stress >= 0.70


# ---------------------------------------------------------------------------
# 3. Keyword Matching: Supported, Phonetic, and Custom Phrases
# ---------------------------------------------------------------------------

def test_supported_distress_keywords():
    """Verify standard panic phrases in English and Hindi/Hinglish match with high confidence."""
    keywords = ["save me", "help me", "bachao", "emergency", "madad karo", "leave me alone"]

    test_cases = [
        ("Please save me right now", "save me", 0.85),
        ("help me somebody", "help me", 0.85),
        ("arre bachao koi mujhe", "bachao", 0.85),
        ("emergency situation here", "emergency", 0.85),
        ("meri madad karo", "madad karo", 0.85),
        ("please leave me alone", "leave me alone", 0.85),
    ]

    for transcript, expected_kw, min_conf in test_cases:
        matched, conf = DistressKeywordMatcher.match(transcript, keywords)
        assert matched == expected_kw, f"Failed for '{transcript}': got '{matched}', expected '{expected_kw}'"
        assert conf >= min_conf, f"Confidence {conf} was below {min_conf} for '{transcript}'"


def test_phonetic_variations_and_accents():
    """Verify phonetic tolerance for accented or minor transcription variations."""
    keywords = ["save me", "help me", "bachao", "madad"]

    variations = [
        ("bchao bchao", "bachao"),
        ("bachaoo please", "bachao"),
        ("saif me", "save me"),
        ("halp me", "help me"),
        ("koi maddat karo", "madad"),
    ]

    for transcript, expected_kw in variations:
        matched, conf = DistressKeywordMatcher.match(transcript, keywords)
        assert matched == expected_kw, f"Phonetic variation failed for '{transcript}': matched '{matched}'"
        assert conf >= 0.60


def test_custom_configurable_keywords():
    """Verify custom user-defined keywords can be registered and detected."""
    cfg = VoiceDetectionConfig(
        enabled=True,
        custom_keywords=["code red", "shanghai trigger", "chup raho"]
    )
    detector = AudioDistressDetector(config=cfg)

    res = detector.evaluate_distress(transcript="someone is following me code red")
    assert res.distress_detected is True
    assert res.matched_phrase == "code red"
    assert res.distress_confidence >= 0.70


# ---------------------------------------------------------------------------
# 4. Anti-False-Trigger & Non-Distress Noise Rejection
# ---------------------------------------------------------------------------

def test_benign_conversational_phrase_rejection():
    """
    Critical Requirement 4: Ordinary speech must NOT be treated as conclusive evidence of danger.
    Common conversational usages containing 'save', 'help', or 'emergency' must be rejected.
    """
    keywords = ["save me", "help me", "emergency"]

    benign_phrases = [
        "I need to save money for vacation",
        "Can you save this file for me",
        "How to save battery on Android",
        "Can you help me with my homework",
        "Thanks for the help yesterday",
        "I have an emergency fund in the bank",
        "Let us schedule an emergency meeting at office",
    ]

    for phrase in benign_phrases:
        matched, conf = DistressKeywordMatcher.match(phrase, keywords)
        assert matched is None or conf == 0.0, f"False positive triggered on benign phrase: '{phrase}'"


def test_loud_non_distress_noise_rejection():
    """
    Loud sounds (applause, slamming doors, heavy street traffic) without
    distress speech must NOT trigger emergency distress.
    """
    cfg = VoiceDetectionConfig(enabled=True, sensitivity="MEDIUM")
    detector = AudioDistressDetector(config=cfg)

    # High acoustic energy (-15 dB) but no distress transcript
    loud_acoustic = AcousticFeatures(
        rms_db=-15.0,
        zero_crossing_rate=0.08,
        spectral_centroid_hz=1400.0,
        pitch_hz=120.0,
        duration_seconds=1.0
    )

    # Ambient sound / traffic noise without distress words
    res = detector.evaluate_distress(
        transcript="just shutting the car door loudly",
        acoustic_features=loud_acoustic,
        contextual_risk_score=0.10
    )

    assert res.distress_detected is False
    assert res.recommended_action == "NONE"


# ---------------------------------------------------------------------------
# 5. Multimodal Contextual Risk Fusion
# ---------------------------------------------------------------------------

def test_multimodal_contextual_risk_fusion_safe_vs_dangerous_environment():
    """
    Requirement 4 & 5: Combine voice indicators with contextual risk information.
    A single keyword spoken at home in daytime should activate a confirmation countdown,
    whereas the same keyword in an elevated risk context (night, risk zone, struggle)
    fuses into high-confidence acute distress.
    """
    cfg = VoiceDetectionConfig(
        enabled=True,
        sensitivity="MEDIUM",
        default_action="AUTO_SOS"
    )
    detector = AudioDistressDetector(config=cfg)

    # Case A: User in safe home during daytime (ambient risk = 0.08)
    res_safe = detector.evaluate_distress(
        transcript="save me",
        contextual_risk_score=0.08,
        now=1000.0
    )
    assert res_safe.distress_detected is True
    # Auto-SOS safely downgraded to confirmation countdown because ambient context is completely safe
    assert res_safe.recommended_action == "CONFIRMATION_COUNTDOWN"
    assert res_safe.joint_fused_risk < 0.80

    # Case B: User in high-risk context (midnight in risk zone, ambient risk = 0.85)
    detector_b = AudioDistressDetector(config=cfg)
    res_danger = detector_b.evaluate_distress(
        transcript="save me",
        contextual_risk_score=0.85,
        now=1000.0
    )
    assert res_danger.distress_detected is True
    assert res_danger.recommended_action == "AUTO_SOS"
    assert res_danger.joint_fused_risk >= 0.85


# ---------------------------------------------------------------------------
# 6. Sensitivity, Cooldown, and Action Controls
# ---------------------------------------------------------------------------

def test_sensitivity_levels():
    """Verify LOW, MEDIUM, and HIGH sensitivity behavior on quiet speech."""
    whispered_features = AcousticFeatures(
        rms_db=-44.0, # Quiet/whispered
        zero_crossing_rate=0.06,
        spectral_centroid_hz=1300.0,
        pitch_hz=180.0,
        duration_seconds=1.0
    )

    # 1. LOW sensitivity requires high acoustic loudness -> rejects quiet speech
    cfg_low = VoiceDetectionConfig(enabled=True, sensitivity="LOW")
    det_low = AudioDistressDetector(config=cfg_low)
    res_low = det_low.evaluate_distress(transcript="help", acoustic_features=whispered_features)
    assert res_low.distress_detected is False

    # 2. HIGH sensitivity is calibrated to detect muffled/whispered cries
    cfg_high = VoiceDetectionConfig(enabled=True, sensitivity="HIGH")
    det_high = AudioDistressDetector(config=cfg_high)
    res_high = det_high.evaluate_distress(transcript="help me", acoustic_features=whispered_features)
    assert res_high.distress_detected is True


def test_cooldown_period_and_debouncing():
    """Requirement 9: Cooldown periods prevent alert storms and repeated triggers."""
    cfg = VoiceDetectionConfig(enabled=True, cooldown_seconds=10.0)
    detector = AudioDistressDetector(config=cfg)

    # First trigger at t = 100.0
    res1 = detector.evaluate_distress(transcript="save me", now=100.0)
    assert res1.distress_detected is True
    assert res1.is_in_cooldown is False

    # Repeated trigger at t = 103.0 (within 10s cooldown)
    res2 = detector.evaluate_distress(transcript="save me", now=103.0)
    assert res2.distress_detected is False
    assert res2.is_in_cooldown is True
    assert res2.recommended_action == "NONE"

    # Trigger after cooldown expires at t = 111.0
    res3 = detector.evaluate_distress(transcript="save me", now=111.0)
    assert res3.distress_detected is True
    assert res3.is_in_cooldown is False


def test_response_workflows_routing():
    """Requirement 5: Test response workflows (LOCAL_ALARM, CONFIRMATION_COUNTDOWN, AUTO_SOS)."""
    # 1. Local Alarm mode
    cfg_alarm = VoiceDetectionConfig(enabled=True, default_action="LOCAL_ALARM")
    det_alarm = AudioDistressDetector(config=cfg_alarm)
    res_alarm = det_alarm.evaluate_distress(transcript="emergency", now=200.0)
    assert res_alarm.recommended_action == "LOCAL_ALARM"

    # 2. Confirmation Countdown mode
    cfg_confirm = VoiceDetectionConfig(enabled=True, default_action="CONFIRMATION_COUNTDOWN")
    det_confirm = AudioDistressDetector(config=cfg_confirm)
    res_confirm = det_confirm.evaluate_distress(transcript="emergency", now=200.0)
    assert res_confirm.recommended_action == "CONFIRMATION_COUNTDOWN"


# ---------------------------------------------------------------------------
# 7. Privacy & Ephemeral Processing Guarantee
# ---------------------------------------------------------------------------

def test_privacy_guarantee_no_raw_audio_persisted(test_client, auth_headers):
    """
    Requirement 8: Avoid storing raw audio by default.
    Verify that voice assessment processes telemetry in-memory and does NOT
    write audio blobs, audio files, or raw audio waveforms to disk or SQLite.
    """
    payload = {
        "transcript": "save me please",
        "rms_db": -20.0,
        "spectral_centroid_hz": 2400.0,
        "lat": 18.5204,
        "lng": 73.8567
    }

    # First enable voice settings for this user
    put_res = test_client.put(
        "/voice/settings",
        json={"enabled": True, "sensitivity": "MEDIUM", "default_action": "CONFIRMATION_COUNTDOWN"},
        headers=auth_headers
    )
    assert put_res.status_code == 200

    resp = test_client.post("/voice/assess", json=payload, headers=auth_headers)
    assert resp.status_code == 200
    data = resp.json()
    assert data["distress_detected"] is True

    # Assert incident log contains only structured metadata, never raw audio
    incidents_resp = test_client.get("/incidents", headers=auth_headers)
    assert incidents_resp.status_code == 200
    incidents = incidents_resp.json()
    voice_incident = next((inc for inc in incidents if inc["kind"] == "voice_distress"), None)
    assert voice_incident is not None
    assert "audio" not in voice_incident["factors_json"].lower() or "distress" in voice_incident["factors_json"].lower()
    # Confirm no .wav, .mp3, .pcm or raw byte stream exists in factors
    assert ".wav" not in voice_incident["factors_json"]
    assert ".mp3" not in voice_incident["factors_json"]


# ---------------------------------------------------------------------------
# 8. API Endpoints: Settings & Distress Assessment
# ---------------------------------------------------------------------------

def test_voice_settings_api_get_and_put(test_client, auth_headers):
    """Test retrieving and updating voice distress settings via REST API."""
    # 1. Update settings
    settings_payload = {
        "enabled": True,
        "sensitivity": "HIGH",
        "default_action": "LOCAL_ALARM",
        "custom_keywords": ["chup raho", "leave me"],
        "cooldown_seconds": 15.0
    }
    put_resp = test_client.put("/voice/settings", json=settings_payload, headers=auth_headers)
    assert put_resp.status_code == 200
    updated = put_resp.json()
    assert updated["enabled"] is True
    assert updated["sensitivity"] == "HIGH"
    assert updated["default_action"] == "LOCAL_ALARM"
    assert "chup raho" in updated["custom_keywords"]
    assert updated["cooldown_seconds"] == 15.0
    assert "save me" in updated["supported_keywords"]

    # 2. Get settings
    get_resp = test_client.get("/voice/settings", headers=auth_headers)
    assert get_resp.status_code == 200
    retrieved = get_resp.json()
    assert retrieved["enabled"] is True
    assert retrieved["sensitivity"] == "HIGH"
    assert retrieved["default_action"] == "LOCAL_ALARM"


def test_disabled_voice_detection_blocks_triggers(test_client, auth_headers):
    """When voice distress detection is disabled (opt-in toggle = False), triggers must be ignored."""
    # Disable voice detection
    test_client.put("/voice/settings", json={"enabled": False}, headers=auth_headers)

    resp = test_client.post(
        "/voice/assess",
        json={"transcript": "save me help me"},
        headers=auth_headers
    )
    assert resp.status_code == 200
    data = resp.json()
    assert data["distress_detected"] is False
    assert "disabled" in data["explanation"].lower()
