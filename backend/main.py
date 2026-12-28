"""
SafeHer+ Backend API
---------------------
Full risk-engine backend covering the spec's 19 feature groups. Runnable
end-to-end with SQLite (zero external setup).

Run:
    pip install -r requirements.txt
    uvicorn main:app --reload --port 8000
    open http://127.0.0.1:8000/docs
"""
import hashlib
import html
import json
import math
import secrets
import urllib.request
from datetime import datetime, timedelta
import logging
import os
import re
import time
from collections import defaultdict
from threading import Lock
from typing import List, Optional, Dict, Any, Tuple

import joblib
import numpy as np
from fastapi import FastAPI, Depends, HTTPException, status, Request
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse
from fastapi.security import OAuth2PasswordBearer, OAuth2PasswordRequestForm
from fastapi.middleware.cors import CORSMiddleware
from jose import JWTError, jwt
from passlib.context import CryptContext
from pydantic import BaseModel, Field, field_validator
from sqlalchemy import create_engine, Column, Integer, String, Float, DateTime, ForeignKey, Boolean, Text, func, text
from sqlalchemy.orm import declarative_base, sessionmaker, relationship, Session
from notification_service import NotificationService
from audio_distress_detector import AudioDistressDetector, VoiceDetectionConfig, AcousticFeatures, VoiceDistressResult

logger = logging.getLogger("safeher.api")

# ---------------------------------------------------------------------------
# Config & Security Safeguards
# ---------------------------------------------------------------------------
SAFEHER_ENV = os.getenv("SAFEHER_ENV", "development").lower()
RAW_SECRET_KEY = os.getenv("SAFEHER_SECRET_KEY")

if SAFEHER_ENV in ("production", "prod"):
    if not RAW_SECRET_KEY or RAW_SECRET_KEY in ("CHANGE_ME_IN_PRODUCTION", "dev_secret_insecure_only_for_testing_and_local_dev") or len(RAW_SECRET_KEY) < 32:
        raise RuntimeError("CRITICAL SECURITY ERROR: SAFEHER_SECRET_KEY must be configured with at least 32 characters in production environments.")
    SECRET_KEY = RAW_SECRET_KEY
else:
    SECRET_KEY = RAW_SECRET_KEY or "dev_secret_insecure_only_for_testing_and_local_dev"

ALGORITHM = os.getenv("SAFEHER_ALGORITHM", "HS256")
if ALGORITHM.lower() == "none":
    raise ValueError("Insecure JWT algorithm 'none' is strictly prohibited.")

ACCESS_TOKEN_EXPIRE_MINUTES = int(os.getenv("SAFEHER_ACCESS_TOKEN_EXPIRE_MINUTES", str(60 * 24)))
SOS_COUNTDOWN_SECONDS = int(os.getenv("SAFEHER_SOS_COUNTDOWN_SECONDS", "15"))
ESCALATION_STREAK_REQUIRED = int(os.getenv("SAFEHER_ESCALATION_STREAK_REQUIRED", "2"))

# Rate limiting
AUTH_RATE_LIMIT = int(os.getenv("SAFEHER_AUTH_RATE_LIMIT", "30"))
SOS_RATE_LIMIT = int(os.getenv("SAFEHER_SOS_RATE_LIMIT", "10"))
TRACK_RATE_LIMIT = int(os.getenv("SAFEHER_TRACK_RATE_LIMIT", "30"))
MAX_ACCEPTABLE_LOCATION_ACCURACY_M = float(os.getenv("SAFEHER_MAX_LOCATION_ACCURACY_M", "150.0"))
PUBLIC_BASE_URL = os.getenv("SAFEHER_PUBLIC_BASE_URL", "").strip().rstrip("/")

class InMemoryRateLimiter:
    """Thread-safe sliding-window in-memory rate limiter."""
    def __init__(self):
        self._lock = Lock()
        self._requests: Dict[str, List[float]] = defaultdict(list)

    def is_allowed(self, key: str, max_requests: int, window_seconds: float = 60.0) -> Tuple[bool, int]:
        now = time.time()
        with self._lock:
            cutoff = now - window_seconds
            timestamps = [t for t in self._requests[key] if t > cutoff]
            if len(timestamps) >= max_requests:
                earliest = timestamps[0]
                retry_after = max(1, int(earliest + window_seconds - now))
                self._requests[key] = timestamps
                return False, retry_after
            timestamps.append(now)
            self._requests[key] = timestamps
            return True, 0

    def reset_for_testing(self):
        with self._lock:
            self._requests.clear()

rate_limiter = InMemoryRateLimiter()

DATABASE_URL = os.getenv("SAFEHER_DATABASE_URL", "sqlite:///./safeher.db")
connect_args = {"check_same_thread": False} if DATABASE_URL.startswith("sqlite") else {}
engine = create_engine(DATABASE_URL, connect_args=connect_args)
SessionLocal = sessionmaker(autocommit=False, autoflush=False, bind=engine)
Base = declarative_base()

pwd_context = CryptContext(schemes=["bcrypt"], deprecated="auto")
oauth2_scheme = OAuth2PasswordBearer(tokenUrl="auth/login")

RISK_LEVELS = ["NORMAL", "SLIGHTLY_UNUSUAL", "ELEVATED_RISK", "HIGH_RISK", "CRITICAL"]


def level_from_score(score: float) -> str:
    if score < 0.20: return "NORMAL"
    if score < 0.40: return "SLIGHTLY_UNUSUAL"
    if score < 0.60: return "ELEVATED_RISK"
    if score < 0.80: return "HIGH_RISK"
    return "CRITICAL"


def haversine_m(lat1, lng1, lat2, lng2) -> float:
    r = 6371000
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dphi = math.radians(lat2 - lat1)
    dlmb = math.radians(lng2 - lng1)
    a = math.sin(dphi / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dlmb / 2) ** 2
    return 2 * r * math.asin(math.sqrt(a))


def bearing_deg(lat1, lng1, lat2, lng2) -> float:
    """True bearing from point1 to point2, 0..360."""
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dlng = math.radians(lng2 - lng1)
    x = math.sin(dlng) * math.cos(p2)
    y = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dlng)
    return (math.degrees(math.atan2(x, y)) + 360.0) % 360.0


def destination_point_m(lat, lng, bearing, dist_m):
    """Lat/lng reached after travelling dist_m along a great circle with
    constant initial bearing (Spherical Law of Cosines / forward formula)."""
    r = 6371000.0
    p1, l1 = math.radians(lat), math.radians(lng)
    brng = math.radians(bearing)
    angular = dist_m / r
    p2 = math.asin(math.sin(p1) * math.cos(angular) + math.cos(p1) * math.sin(angular) * math.cos(brng))
    l2 = l1 + math.atan2(math.sin(brng) * math.sin(angular) * math.cos(p1),
                         math.cos(angular) - math.sin(p1) * math.sin(p2))
    lng2 = (math.degrees(l2) + 540.0) % 360.0 - 180.0
    return round(math.degrees(p2), 6), round(lng2, 6)


# ---------------------------------------------------------------------------
# DB models
# ---------------------------------------------------------------------------
class User(Base):
    __tablename__ = "users"
    id = Column(Integer, primary_key=True, index=True)
    name = Column(String, nullable=False)
    email = Column(String, unique=True, index=True, nullable=False)
    hashed_password = Column(String, nullable=False)
    is_admin = Column(Boolean, default=False)
    role = Column(String, default="user") # "user" | "admin"
    contacts = relationship("Contact", cascade="all, delete-orphan")
    locations = relationship("LocationPing", cascade="all, delete-orphan")
    alerts = relationship("SOSAlert", cascade="all, delete-orphan")
    places = relationship("FrequentPlace", cascade="all, delete-orphan")
    incidents = relationship("Incident", cascade="all, delete-orphan")
    voice_setting = relationship("UserVoiceSetting", uselist=False, cascade="all, delete-orphan")
    monitoring_setting = relationship("UserMonitoringSetting", uselist=False, cascade="all, delete-orphan")
    personalization_setting = relationship("UserPersonalizationSetting", uselist=False, cascade="all, delete-orphan")


class Contact(Base):
    __tablename__ = "contacts"
    id = Column(Integer, primary_key=True, index=True)
    name = Column(String, nullable=False)
    country_code = Column(String, default="+91", nullable=False)
    phone = Column(String, nullable=False)
    phone_normalized = Column(String, index=True, nullable=True)
    relationship = Column(String, default="Family", nullable=False)
    priority = Column(Integer, default=1, nullable=False)
    is_selected = Column(Boolean, default=True, nullable=False)
    updated_at = Column(DateTime, default=datetime.utcnow)
    owner_id = Column(Integer, ForeignKey("users.id"))


class UserEmergencyContactSetting(Base):
    """Per-user emergency calling, location-sharing, and privacy consent settings."""
    __tablename__ = "user_contact_settings"
    id = Column(Integer, primary_key=True, index=True)
    user_id = Column(Integer, ForeignKey("users.id"), unique=True, nullable=False)
    emergency_calling_enabled = Column(Boolean, default=False)
    call_priority_only = Column(Boolean, default=True)
    call_confirmation_required = Column(Boolean, default=True)
    location_sharing_enabled = Column(Boolean, default=True)
    location_sharing_mode = Column(String, default="EMERGENCY_ONLY")  # EMERGENCY_ONLY | ACTIVE_JOURNEY | LIVE_CONTINUOUS
    include_live_tracking_link = Column(Boolean, default=True)
    consent_accepted = Column(Boolean, default=False)
    consent_timestamp = Column(DateTime, nullable=True)
    privacy_policy_version = Column(String, default="1.0.0")
    updated_at = Column(DateTime, default=datetime.utcnow)


class LocationPing(Base):
    __tablename__ = "locations"
    id = Column(Integer, primary_key=True, index=True)
    client_id = Column(String, index=True, nullable=True)
    lat = Column(Float, nullable=False)
    lng = Column(Float, nullable=False)
    accuracy_m = Column(Float, nullable=True)
    speed_mps = Column(Float, default=0.0)
    timestamp = Column(DateTime, default=datetime.utcnow)
    was_offline = Column(Boolean, default=False)   # queued on-device, synced late
    journey_client_id = Column(String, index=True, nullable=True)
    sharing_session_id = Column(Integer, ForeignKey("emergency_location_sessions.id"), nullable=True, index=True)
    owner_id = Column(Integer, ForeignKey("users.id"))


class EmergencyLocationSession(Base):
    """Time-limited, token-gated emergency location sharing session."""
    __tablename__ = "emergency_location_sessions"
    id = Column(Integer, primary_key=True, index=True)
    owner_id = Column(Integer, ForeignKey("users.id"), nullable=False, index=True)
    sos_alert_id = Column(Integer, ForeignKey("sos_alerts.id"), nullable=True, index=True)
    public_id = Column(String, unique=True, index=True, nullable=False)
    token_hash = Column(String, unique=True, index=True, nullable=False)
    status = Column(String, default="active", index=True)  # active | stopped | resolved | expired | revoked
    reason = Column(String, default="emergency_sos")
    update_interval_seconds = Column(Integer, default=10)
    created_at = Column(DateTime, default=datetime.utcnow)
    expires_at = Column(DateTime, nullable=False)
    revoked_at = Column(DateTime, nullable=True)
    resolved_at = Column(DateTime, nullable=True)
    last_lat = Column(Float, nullable=True)
    last_lng = Column(Float, nullable=True)
    last_accuracy_m = Column(Float, nullable=True)
    last_speed_mps = Column(Float, default=0.0)
    last_location_at = Column(DateTime, nullable=True)
    access_count = Column(Integer, default=0)
    recent_trail_json = Column(Text, default="[]")


class FrequentPlace(Base):
    """Learned behavioral profile: places the user visits often."""
    __tablename__ = "frequent_places"
    id = Column(Integer, primary_key=True, index=True)
    lat = Column(Float, nullable=False)
    lng = Column(Float, nullable=False)
    label = Column(String, default="Frequent place")
    visit_count = Column(Integer, default=1)
    typical_hour_start = Column(Integer, default=0)
    typical_hour_end = Column(Integer, default=23)
    owner_id = Column(Integer, ForeignKey("users.id"))


class RiskZone(Base):
    """Admin-curated or crowd-derived geographic risk areas."""
    __tablename__ = "risk_zones"
    id = Column(Integer, primary_key=True, index=True)
    lat = Column(Float, nullable=False)
    lng = Column(Float, nullable=False)
    radius_m = Column(Float, default=300.0)
    risk_score = Column(Float, default=0.5)  # 0-1
    label = Column(String, default="Reported risk area")


class Journey(Base):
    __tablename__ = "journeys"
    id = Column(Integer, primary_key=True, index=True)
    client_id = Column(String, index=True, nullable=True)
    owner_id = Column(Integer, ForeignKey("users.id"))
    dest_lat = Column(Float, nullable=False)
    dest_lng = Column(Float, nullable=False)
    origin_lat = Column(Float, nullable=False)
    origin_lng = Column(Float, nullable=False)
    status = Column(String, default="active")  # active | completed | alerted | cancelled
    last_lat = Column(Float, nullable=True)
    last_lng = Column(Float, nullable=True)
    last_ping_at = Column(DateTime, default=datetime.utcnow)
    started_at = Column(DateTime, default=datetime.utcnow)
    max_deviation_m = Column(Float, default=300.0)


class Incident(Base):
    """Every anomaly / risk assessment / emergency event, for history + explainability."""
    __tablename__ = "incidents"
    id = Column(Integer, primary_key=True, index=True)
    client_id = Column(String, index=True, nullable=True)
    owner_id = Column(Integer, ForeignKey("users.id"))
    kind = Column(String)                 # anomaly | risk_assessment | sos | journey_alert
    risk_level = Column(String)
    risk_score = Column(Float)
    factors_json = Column(Text)           # AI explanation breakdown
    lat = Column(Float, nullable=True)
    lng = Column(Float, nullable=True)
    timestamp = Column(DateTime, default=datetime.utcnow)
    is_confirmed_incident = Column(Boolean, default=False, index=True)
    journey_id = Column(Integer, ForeignKey("journeys.id"), nullable=True, index=True)
    journey_client_id = Column(String, index=True, nullable=True)
    data_quality_json = Column(Text, nullable=True)
    safety_disclaimer = Column(Text, nullable=True)

    @property
    def event_classification(self) -> str:
        return "CONFIRMED_INCIDENT" if self.is_confirmed_incident else "ESTIMATED_RISK_ASSESSMENT"


class SOSAlert(Base):
    __tablename__ = "sos_alerts"
    id = Column(Integer, primary_key=True, index=True)
    client_id = Column(String, index=True, nullable=True)
    lat = Column(Float, nullable=True)
    lng = Column(Float, nullable=True)
    reason = Column(String, default="manual")
    risk_score = Column(Float, default=0.0)
    status = Column(String, default="confirmed")  # armed | cancelled | confirmed
    escalate_at = Column(DateTime, nullable=True)
    delivered_via = Column(String, default="network")  # network | sms_composer_fallback | queued_offline
    network_delivery_status = Column(String, default="pending")  # pending | fcm_accepted | simulated_mock_unverified | no_devices_registered | failed
    network_delivery_verified = Column(Boolean, default=False)
    network_dispatch_attempts = Column(Integer, default=0)
    last_dispatch_attempt_at = Column(DateTime, nullable=True)
    dispatch_error = Column(String, nullable=True)
    timestamp = Column(DateTime, default=datetime.utcnow)
    owner_id = Column(Integer, ForeignKey("users.id"))


class GuardianTrust(Base):
    """A person the user has explicitly trusted to watch their live position.

    The guardian logs in with the email stored here (they register their own
    account) and can then call GET /users/{id}/location/latest to see the
    tracked user's last fix — plus a short extrapolated path prediction when
    the phone has gone quiet (powered off, dead battery, or lost signal)."""
    __tablename__ = "guardian_trusts"
    id = Column(Integer, primary_key=True, index=True)
    owner_id = Column(Integer, ForeignKey("users.id"), nullable=False)
    guardian_email = Column(String, index=True, nullable=False)
    created_at = Column(DateTime, default=datetime.utcnow)


class DeviceToken(Base):
    """FCM push token a phone registers so the backend could target it directly
    (SOS acknowledgement, guardian alerts). Registered on FCM refresh."""
    __tablename__ = "device_tokens"
    id = Column(Integer, primary_key=True, index=True)
    user_id = Column(Integer, ForeignKey("users.id"), nullable=False)
    token = Column(String, index=True, nullable=False)
    platform = Column(String, default="android")
    updated_at = Column(DateTime, default=datetime.utcnow)


class UserVoiceSetting(Base):
    """Stores user preferences for optional voice-based distress detection,
    sensitivity level, response action, custom trigger phrases, and cooldown."""
    __tablename__ = "user_voice_settings"
    id = Column(Integer, primary_key=True, index=True)
    user_id = Column(Integer, ForeignKey("users.id"), unique=True, nullable=False)
    enabled = Column(Boolean, default=False)
    sensitivity = Column(String, default="MEDIUM")
    default_action = Column(String, default="CONFIRMATION_COUNTDOWN")
    custom_keywords_json = Column(Text, default="[]")
    cooldown_seconds = Column(Float, default=12.0)
    updated_at = Column(DateTime, default=datetime.utcnow)


class UserMonitoringSetting(Base):
    """Adaptive context-aware monitoring configurations (polling intervals, sensor duty cycle, retention)."""
    __tablename__ = "user_monitoring_settings"
    id = Column(Integer, primary_key=True, index=True)
    user_id = Column(Integer, ForeignKey("users.id"), unique=True, nullable=False)
    profile = Column(String, default="BALANCED")  # BATTERY_SAVER | BALANCED | HIGH_VIGILANCE | CUSTOM
    idle_interval_s = Column(Integer, default=120)
    journey_interval_s = Column(Integer, default=20)
    deviated_interval_s = Column(Integer, default=5)
    night_interval_s = Column(Integer, default=10)
    retention_days = Column(Integer, default=90)
    updated_at = Column(DateTime, default=datetime.utcnow)


class UserPersonalizationSetting(Base):
    """Optional, consented behavioral profile and robust baseline statistics."""
    __tablename__ = "user_personalization_settings"
    id = Column(Integer, primary_key=True, index=True)
    user_id = Column(Integer, ForeignKey("users.id"), unique=True, nullable=False)
    enabled = Column(Boolean, default=False)
    consent_given = Column(Boolean, default=False)
    consent_timestamp = Column(DateTime, nullable=True)
    data_policy_version = Column(String, default="1.0.0")
    observation_count = Column(Integer, default=0)
    active_days = Column(Integer, default=0)
    status = Column(String, default="DISABLED")
    confidence_score = Column(Float, default=0.0)
    baseline_stats_json = Column(Text, default="{}")
    updated_at = Column(DateTime, default=datetime.utcnow)


Base.metadata.create_all(bind=engine)

def ensure_columns():
    db = SessionLocal()
    try:
        UserPersonalizationSetting.__table__.create(bind=engine, checkfirst=True)
        UserEmergencyContactSetting.__table__.create(bind=engine, checkfirst=True)
        EmergencyLocationSession.__table__.create(bind=engine, checkfirst=True)
    except Exception:
        pass
    try:
        for table, col_def in [
            ("users", "is_admin BOOLEAN DEFAULT 0"),
            ("users", "role VARCHAR DEFAULT 'user'"),
            ("contacts", "country_code VARCHAR DEFAULT '+91'"),
            ("contacts", "phone_normalized VARCHAR"),
            ("contacts", "relationship VARCHAR DEFAULT 'Family'"),
            ("contacts", "priority INTEGER DEFAULT 1"),
            ("contacts", "is_selected BOOLEAN DEFAULT 1"),
            ("contacts", "updated_at DATETIME"),
            ("locations", "client_id VARCHAR"),
            ("locations", "accuracy_m FLOAT"),
            ("locations", "journey_client_id VARCHAR"),
            ("locations", "sharing_session_id INTEGER"),
            ("journeys", "client_id VARCHAR"),
            ("sos_alerts", "client_id VARCHAR"),
            ("sos_alerts", "network_delivery_status VARCHAR DEFAULT 'pending'"),
            ("sos_alerts", "network_delivery_verified BOOLEAN DEFAULT 0"),
            ("sos_alerts", "network_dispatch_attempts INTEGER DEFAULT 0"),
            ("sos_alerts", "last_dispatch_attempt_at DATETIME"),
            ("sos_alerts", "dispatch_error VARCHAR"),
            ("incidents", "client_id VARCHAR"),
            ("incidents", "is_confirmed_incident BOOLEAN DEFAULT 0"),
            ("incidents", "journey_id INTEGER"),
            ("incidents", "journey_client_id VARCHAR"),
            ("incidents", "data_quality_json TEXT"),
            ("incidents", "safety_disclaimer TEXT"),
        ]:
            try:
                db.execute(text(f"ALTER TABLE {table} ADD COLUMN {col_def}"))
                db.commit()
            except Exception:
                db.rollback()
    finally:
        db.close()
ensure_columns()

# seed a couple of demo risk zones if empty
def seed_risk_zones():
    db = SessionLocal()
    try:
        if db.query(RiskZone).count() == 0:
            db.add_all([
                RiskZone(lat=18.6298, lng=73.8073, radius_m=400, risk_score=0.65, label="Poorly lit stretch (reported)"),
                RiskZone(lat=18.6450, lng=73.7900, radius_m=250, risk_score=0.35, label="Isolated area after 10pm"),
            ])
            db.commit()
    finally:
        db.close()
seed_risk_zones()

# ---------------------------------------------------------------------------
# Pydantic schemas
# ---------------------------------------------------------------------------
class UserCreate(BaseModel):
    name: str = Field(..., min_length=1, max_length=100)
    email: str = Field(..., min_length=3, max_length=254)
    password: str = Field(..., min_length=8, max_length=128)

    @field_validator("email")
    @classmethod
    def validate_email_format(cls, v: str) -> str:
        v = v.strip().lower()
        if "@" not in v or "." not in v.split("@")[-1] or len(v.split("@")[0]) == 0:
            raise ValueError("Invalid email format")
        return v

    @field_validator("password")
    @classmethod
    def validate_password_strength(cls, v: str) -> str:
        if len(v) < 8:
            raise ValueError("Password must be at least 8 characters long")
        if len(v) > 128:
            raise ValueError("Password must not exceed 128 characters")
        return v

class UserOut(BaseModel):
    id: int
    name: str
    email: str
    is_admin: bool = False
    role: str = "user"
    class Config: from_attributes = True

class Token(BaseModel):
    access_token: str
    token_type: str = "bearer"

class ContactIn(BaseModel):
    name: str
    phone: str
    country_code: Optional[str] = None
    relationship: str = "Family"
    priority: int = 1
    is_selected: bool = True


class ContactOut(BaseModel):
    id: int
    name: str
    country_code: str = "+91"
    phone: str
    phone_normalized: Optional[str] = None
    relationship: str = "Family"
    priority: int = 1
    is_selected: bool = True
    updated_at: Optional[datetime] = None

    class Config:
        from_attributes = True


class ContactSelectionIn(BaseModel):
    selected_ids: List[int] = Field(default_factory=list)


class EmergencyContactSettingsIn(BaseModel):
    emergency_calling_enabled: Optional[bool] = None
    call_priority_only: Optional[bool] = None
    call_confirmation_required: Optional[bool] = None
    location_sharing_enabled: Optional[bool] = None
    location_sharing_mode: Optional[str] = None
    include_live_tracking_link: Optional[bool] = None
    consent_accepted: Optional[bool] = None


class EmergencyContactSettingsOut(BaseModel):
    emergency_calling_enabled: bool
    call_priority_only: bool
    call_confirmation_required: bool
    location_sharing_enabled: bool
    location_sharing_mode: str
    include_live_tracking_link: bool
    consent_accepted: bool
    consent_timestamp: Optional[datetime] = None
    privacy_policy_version: str
    privacy_notice: str


class ContactTestIn(BaseModel):
    lat: Optional[float] = Field(None, ge=-90.0, le=90.0)
    lng: Optional[float] = Field(None, ge=-180.0, le=180.0)
    include_sample_location: bool = True

class LocationIn(BaseModel):
    client_id: Optional[str] = None
    lat: float = Field(..., ge=-90.0, le=90.0)
    lng: float = Field(..., ge=-180.0, le=180.0)
    accuracy_m: Optional[float] = Field(None, ge=0.0, le=50000.0)
    speed_mps: float = 0.0
    was_offline: bool = False
    timestamp: Optional[datetime] = None  # client-side time, for offline-queued pings
    journey_client_id: Optional[str] = None
    sharing_session_id: Optional[str] = None


class LocationShareStartIn(BaseModel):
    sos_alert_id: Optional[int] = None
    duration_minutes: int = Field(60, ge=5, le=480)
    update_interval_seconds: int = Field(10, ge=5, le=120)
    reason: str = Field("emergency_sos", max_length=60)
    lat: Optional[float] = Field(None, ge=-90.0, le=90.0)
    lng: Optional[float] = Field(None, ge=-180.0, le=180.0)
    accuracy_m: Optional[float] = Field(None, ge=0.0, le=50000.0)
    speed_mps: float = 0.0


class LocationShareSessionOut(BaseModel):
    session_public_id: str
    status: str
    reason: str
    update_interval_seconds: int
    created_at: datetime
    expires_at: datetime
    tracking_token: Optional[str] = None
    tracking_url: Optional[str] = None
    google_maps_url: Optional[str] = None
    last_lat: Optional[float] = None
    last_lng: Optional[float] = None
    last_accuracy_m: Optional[float] = None
    last_location_at: Optional[datetime] = None


class LocationShareStatusOut(BaseModel):
    active: bool
    session: Optional[LocationShareSessionOut] = None


class LocationShareUpdateIn(BaseModel):
    session_public_id: Optional[str] = None
    client_id: Optional[str] = None
    lat: float = Field(..., ge=-90.0, le=90.0)
    lng: float = Field(..., ge=-180.0, le=180.0)
    accuracy_m: Optional[float] = Field(None, ge=0.0, le=50000.0)
    speed_mps: float = 0.0
    was_offline: bool = False
    timestamp: Optional[datetime] = None
    reject_inaccurate: bool = True


class LocationShareUpdateOut(BaseModel):
    accepted: bool
    session_active: bool
    status: str
    session_public_id: Optional[str] = None
    google_maps_url: Optional[str] = None
    warning: Optional[str] = None
    timestamp: datetime


class LocationShareStopIn(BaseModel):
    session_public_id: Optional[str] = None
    resolution_status: str = "stopped"  # stopped | resolved | revoked


class PublicTrackTrailPoint(BaseModel):
    lat: float
    lng: float
    accuracy_m: Optional[float] = None
    timestamp: datetime


class PublicTrackOut(BaseModel):
    status: str
    display_name: str
    reason: str
    lat: Optional[float] = None
    lng: Optional[float] = None
    accuracy_m: Optional[float] = None
    speed_mps: float = 0.0
    last_location_at: Optional[datetime] = None
    stale_seconds: Optional[float] = None
    expires_at: datetime
    update_interval_seconds: int
    google_maps_url: Optional[str] = None
    recent_trail: List[PublicTrackTrailPoint] = []

class SensorReading(BaseModel):
    accel_mag: float
    jerk: float
    gyro_mag: float
    step_freq: float = 1.5

class RiskContextIn(BaseModel):
    lat: float = Field(..., ge=-90.0, le=90.0, description="Latitude [-90, 90]")
    lng: float = Field(..., ge=-180.0, le=180.0, description="Longitude [-180, 180]")
    hour: Optional[int] = Field(None, ge=0, le=23, description="Hour of day (0-23)")
    stationary_seconds: float = Field(0.0, ge=0.0, le=86400.0, description="Stationary seconds (>= 0)")
    sensor: Optional[SensorReading] = None
    journey_id: Optional[int] = None
    timestamp: Optional[datetime] = None
    # Permission indicators (Only combine permission-approved signals)
    permission_location: bool = True
    permission_motion: bool = True
    permission_audio: bool = True
    # Voice distress fields
    voice_distress_detected: Optional[bool] = False
    voice_distress_confidence: Optional[float] = 0.0
    voice_distress_phrase: Optional[str] = None
    voice_acoustic_stress: Optional[float] = 0.0

class VoiceSettingsIn(BaseModel):
    enabled: bool = False
    sensitivity: str = "MEDIUM"        # "LOW" | "MEDIUM" | "HIGH"
    default_action: str = "CONFIRMATION_COUNTDOWN" # "LOCAL_ALARM" | "CONFIRMATION_COUNTDOWN" | "AUTO_SOS"
    custom_keywords: List[str] = []
    cooldown_seconds: float = 12.0

class VoiceSettingsOut(VoiceSettingsIn):
    supported_keywords: List[str] = []

class VoiceAssessmentIn(BaseModel):
    transcript: Optional[str] = None
    rms_db: Optional[float] = None
    spectral_centroid_hz: Optional[float] = None
    zero_crossing_rate: Optional[float] = None
    lat: Optional[float] = None
    lng: Optional[float] = None
    contextual_risk_score: Optional[float] = None

class VoiceAssessmentOut(BaseModel):
    distress_detected: bool
    distress_confidence: float
    matched_phrase: Optional[str] = None
    acoustic_stress_score: float
    lexical_confidence: float
    joint_fused_risk: float
    recommended_action: str
    explanation: str
    is_in_cooldown: bool = False

class RiskFactor(BaseModel):
    name: str
    value: float
    level: str

class DataQualityOut(BaseModel):
    status: str
    confidence_score: float
    missing_fields: List[str] = []
    stale_fields: List[str] = []
    notes: List[str] = []

class RiskAssessmentOut(BaseModel):
    risk_score: float
    risk_level: str
    risk_category: Optional[str] = "LOW"
    factors: List[RiskFactor]
    explanation: str
    should_escalate: bool
    countdown_seconds: Optional[int] = None
    assessment_timestamp: Optional[str] = None
    data_quality: Optional[DataQualityOut] = None
    mitigating_factors: List[str] = []
    escalating_factors: List[str] = []
    safety_disclaimer: Optional[str] = (
        "Safety Notice: A high risk score indicates an elevated statistical anomaly and "
        "environmental hazard level, NOT proof that an assault, physical emergency, or crime has occurred. "
        "Automated risk scores must never replace human verification or block emergency response."
    )
    # Distinct population model vs. personalized anomaly score fields
    population_risk_score: Optional[float] = None
    population_risk_level: Optional[str] = None
    personalized_anomaly_score: Optional[float] = None
    personalized_anomaly_level: Optional[str] = None
    personalization_status: Optional[str] = None
    personalization_confidence: Optional[float] = None
    is_routine_deviation: Optional[bool] = None
    routine_deviation_explanation: Optional[str] = None

class PersonalizationSettingsIn(BaseModel):
    enabled: bool
    consent_given: bool

class PersonalizationProfileOut(BaseModel):
    enabled: bool
    consent_given: bool
    consent_timestamp: Optional[str] = None
    status: str
    confidence_score: float
    observation_count: int
    active_days: int
    min_observations_required: int
    min_days_required: int
    baseline_summary: Dict[str, Any] = {}
    data_policy_notice: str
    data_policy_version: str

class PersonalizationResetOut(BaseModel):
    message: str
    status: str
    confidence_score: float

class SOSIn(BaseModel):
    client_id: Optional[str] = None
    lat: Optional[float] = Field(None, ge=-90.0, le=90.0)
    lng: Optional[float] = Field(None, ge=-180.0, le=180.0)
    reason: str = "manual"
    risk_score: float = 0.0
    delivered_via: str = "network"
    journey_id: Optional[int] = None
    journey_client_id: Optional[str] = None
    device_metadata: Optional[Dict[str, Any]] = None

class SOSPreparedContactOut(BaseModel):
    id: int
    name: str
    phone_normalized: str
    relationship: str
    priority: int
    status: str = "REQUIRES_USER_ACTION"


class SOSOut(BaseModel):
    id: int
    client_id: Optional[str] = None
    lat: Optional[float]; lng: Optional[float]
    reason: str; risk_score: float; status: str
    delivered_via: str; timestamp: datetime
    tracking_session_id: Optional[str] = None
    tracking_url: Optional[str] = None
    tracking_expires_at: Optional[datetime] = None
    google_maps_url: Optional[str] = None
    network_delivery_status: str = "pending"
    network_delivery_verified: bool = False
    network_dispatch_attempts: int = 0
    prepared_contacts: List[SOSPreparedContactOut] = []
    class Config: from_attributes = True


class SOSDeliveryStatusOut(BaseModel):
    alert_id: int
    client_id: Optional[str] = None
    network_delivery_status: str
    network_delivery_verified: bool
    network_dispatch_attempts: int
    dispatch_error: Optional[str] = None
    last_dispatch_attempt_at: Optional[datetime] = None
    prepared_contacts: List[SOSPreparedContactOut] = []


class SOSRetryOut(BaseModel):
    alert_id: int
    retried: bool
    already_dispatched: bool
    network_delivery_status: str
    network_delivery_verified: bool
    network_dispatch_attempts: int
    detail: str

class SOSCancel(BaseModel):
    alert_id: int

class JourneyStart(BaseModel):
    client_id: Optional[str] = None
    origin_lat: float = Field(..., ge=-90.0, le=90.0)
    origin_lng: float = Field(..., ge=-180.0, le=180.0)
    dest_lat: float = Field(..., ge=-90.0, le=90.0)
    dest_lng: float = Field(..., ge=-180.0, le=180.0)
    max_deviation_m: float = 300.0

class JourneyPing(BaseModel):
    journey_id: int
    lat: float; lng: float

class JourneyOut(BaseModel):
    id: int; status: str
    client_id: Optional[str] = None
    origin_lat: float; origin_lng: float
    dest_lat: float; dest_lng: float
    last_lat: Optional[float]; last_lng: Optional[float]
    started_at: datetime
    class Config: from_attributes = True

class IncidentOut(BaseModel):
    id: int
    kind: str
    risk_level: str
    risk_score: float
    client_id: Optional[str] = None
    factors_json: str
    lat: Optional[float] = None
    lng: Optional[float] = None
    timestamp: datetime
    is_confirmed_incident: bool = False
    event_classification: str = "ESTIMATED_RISK_ASSESSMENT"
    journey_id: Optional[int] = None
    journey_client_id: Optional[str] = None
    safety_disclaimer: Optional[str] = None
    data_quality_json: Optional[str] = None
    class Config: from_attributes = True

class RiskHistoryItemOut(BaseModel):
    id: int
    client_id: Optional[str] = None
    timestamp: datetime
    risk_score: float
    risk_level: str
    risk_category: str
    is_confirmed_incident: bool
    event_classification: str
    journey_id: Optional[int] = None
    journey_client_id: Optional[str] = None
    lat: Optional[float] = None
    lng: Optional[float] = None
    factors: List[Dict[str, Any]] = []
    summary_explanation: Optional[str] = None
    data_quality: Optional[Dict[str, Any]] = None
    safety_disclaimer: Optional[str] = None

class RiskHistoryPaginatedOut(BaseModel):
    items: List[RiskHistoryItemOut]
    total_count: int
    page: int
    limit: int
    total_pages: int
    has_next: bool
    has_prev: bool

class RiskTrendSummary(BaseModel):
    total_assessments: int
    confirmed_incidents_count: int
    average_risk_score: float
    max_risk_score: float
    min_risk_score: float
    risk_velocity_per_hour: float
    high_risk_intervals_count: int
    predominant_risk_category: str

class RiskTimelineBucket(BaseModel):
    bucket_start: datetime
    bucket_end: datetime
    avg_risk_score: float
    max_risk_score: float
    assessment_count: int
    confirmed_incidents: int
    predominant_level: str
    top_factors: List[str] = []

class JourneyTrendSummary(BaseModel):
    journey_id: int
    client_id: Optional[str] = None
    started_at: datetime
    status: str
    avg_risk: float
    max_risk: float
    route_deviation_events: int
    confirmed_incidents: int

class RiskTrendsOut(BaseModel):
    timeframe: str
    start_time: datetime
    end_time: datetime
    summary: RiskTrendSummary
    timeline_buckets: List[RiskTimelineBucket]
    journey_trends: List[JourneyTrendSummary]

class MonitoringConfigIn(BaseModel):
    profile: str = "BALANCED" # BATTERY_SAVER | BALANCED | HIGH_VIGILANCE | CUSTOM
    idle_interval_s: Optional[int] = None
    journey_interval_s: Optional[int] = None
    deviated_interval_s: Optional[int] = None
    night_interval_s: Optional[int] = None
    retention_days: Optional[int] = None

class MonitoringConfigOut(BaseModel):
    profile: str
    journey_state: str # NO_JOURNEY | ACTIVE_ON_ROUTE | ACTIVE_OFF_ROUTE | NOCTURNAL_HAZARD
    current_polling_interval_s: int
    idle_interval_s: int
    journey_interval_s: int
    deviated_interval_s: int
    night_interval_s: int
    retention_days: int
    sensor_duty_cycle: Dict[str, Any]

class HistoryDeleteOut(BaseModel):
    deleted_assessments_count: int
    preserved_confirmed_incidents_count: int
    message: str

class RetentionPruneOut(BaseModel):
    pruned_assessments_count: int
    retention_days: int
    cutoff_date: datetime
    message: str

class RiskZoneIn(BaseModel):
    lat: float = Field(..., ge=-90.0, le=90.0)
    lng: float = Field(..., ge=-180.0, le=180.0)
    radius_m: float = Field(300.0, ge=1.0, le=50000.0)
    risk_score: float = Field(0.5, ge=0.0, le=1.0)
    label: str = Field("Reported risk area", max_length=200)

class RiskZoneOut(RiskZoneIn):
    id: int
    class Config: from_attributes = True

class SyncBatchIn(BaseModel):
    locations: List[LocationIn] = []
    sos_events: List[SOSIn] = []

class OfflineJourneyIn(BaseModel):
    client_id: str
    origin_lat: float
    origin_lng: float
    dest_lat: float
    dest_lng: float
    status: str = "completed"
    max_deviation_m: float = 300.0
    started_at: Optional[datetime] = None
    last_lat: Optional[float] = None
    last_lng: Optional[float] = None
    last_ping_at: Optional[datetime] = None

class OfflineRiskEventIn(BaseModel):
    client_id: Optional[str] = None
    journey_client_id: Optional[str] = None
    risk_score: float
    risk_level: str
    event_type: str = "route_deviation"
    lat: Optional[float] = None
    lng: Optional[float] = None
    timestamp: Optional[datetime] = None

class OfflineRiskAssessmentIn(BaseModel):
    client_id: Optional[str] = None
    lat: float
    lng: float
    hour: Optional[int] = None
    risk_score: float
    risk_level: str
    factors_json: Optional[str] = "{}"
    timestamp: Optional[datetime] = None
    journey_client_id: Optional[str] = None
    journey_id: Optional[int] = None
    is_confirmed_incident: bool = False

class OfflineEmergencyAlertIn(BaseModel):
    client_id: str
    lat: Optional[float] = None
    lng: Optional[float] = None
    trigger_type: str = "MANUAL_SOS"
    risk_score: float = 1.0
    timestamp: Optional[datetime] = None

class OfflineBehaviorObservationIn(BaseModel):
    client_id: Optional[str] = None
    lat: float
    lng: float
    hour_of_day: int
    day_of_week: int
    dwell_minutes: float = 0.0
    is_anomaly: bool = False
    timestamp: Optional[datetime] = None

class ComprehensiveSyncIn(BaseModel):
    journeys: List[OfflineJourneyIn] = []
    locations: List[LocationIn] = []
    risk_events: List[OfflineRiskEventIn] = []
    risk_assessments: List[OfflineRiskAssessmentIn] = []
    emergency_alerts: List[OfflineEmergencyAlertIn] = []
    behavior_observations: List[OfflineBehaviorObservationIn] = []

class GuardianIn(BaseModel):
    guardian_email: str

class GuardianOut(BaseModel):
    id: int
    guardian_email: str
    class Config: from_attributes = True

class DeviceTokenIn(BaseModel):
    token: str
    platform: str = "android"

class DeviceTokenOut(BaseModel):
    id: int
    user_id: int
    token: str
    platform: str
    updated_at: datetime
    class Config: from_attributes = True

class EstimatedFix(BaseModel):
    lat: float; lng: float
    minutes_ahead: float; bearing_deg: float; speed_mps: float; confidence: float
    extrapolated_until: Optional[str] = None

class LatestLocationOut(BaseModel):
    lat: float; lng: float
    speed_mps: float; timestamp: datetime
    stale_seconds: float
    is_online: bool
    last_was_offline: bool
    is_estimated: bool
    estimated: Optional[EstimatedFix] = None

class GuardianTrackOut(LatestLocationOut):
    user_id: int
    user_name: str
    tracked_by: str

# ---------------------------------------------------------------------------
# Auth helpers
# ---------------------------------------------------------------------------
def get_db():
    db = SessionLocal()
    try: yield db
    finally: db.close()

def create_access_token(data: dict):
    to_encode = data.copy()
    to_encode["exp"] = datetime.utcnow() + timedelta(minutes=ACCESS_TOKEN_EXPIRE_MINUTES)
    return jwt.encode(to_encode, SECRET_KEY, algorithm=ALGORITHM)

def get_current_user(token: str = Depends(oauth2_scheme), db: Session = Depends(get_db)) -> User:
    cred_exc = HTTPException(status.HTTP_401_UNAUTHORIZED, "Invalid credentials")
    try:
        payload = jwt.decode(token, SECRET_KEY, algorithms=[ALGORITHM])
        email = payload.get("sub")
        if email is None: raise cred_exc
    except JWTError:
        raise cred_exc
    user = db.query(User).filter(User.email == email).first()
    if user is None: raise cred_exc
    return user

def get_current_admin_user(current_user: User = Depends(get_current_user)) -> User:
    if not (bool(current_user.is_admin) or current_user.role == "admin"):
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Forbidden: Admin privileges required to access this endpoint"
        )
    return current_user

_ML_BUNDLE = None
def get_ml_bundle():
    global _ML_BUNDLE
    if _ML_BUNDLE is None:
        model_path = os.getenv("SAFEHER_MODEL_PATH")
        if not model_path:
            candidate = os.path.join(os.path.dirname(__file__), "model.joblib")
            model_path = candidate if os.path.exists(candidate) else "model.joblib"
        _ML_BUNDLE = joblib.load(model_path)
    return _ML_BUNDLE

def verify_ml_artifacts_on_startup():
    """
    Verifies model artifact presence, dictionary schema, and inference compatibility on startup.
    Fails fast in production if the model artifact is missing or corrupted.
    """
    try:
        bundle = get_ml_bundle()
        if not isinstance(bundle, dict):
            raise ValueError(f"ML bundle must be a dict, got {type(bundle)}")
        for key in ("model", "scaler", "features"):
            if key not in bundle:
                raise ValueError(f"ML bundle missing critical key: {key}")

        features = bundle["features"]
        model = bundle["model"]
        scaler = bundle["scaler"]

        # Run synthetic dry-run inference to verify scikit-learn unpickling & numerical execution
        dummy_x = np.array([[9.81, 0.5, 0.1, 1.5]])
        dummy_scaled = scaler.transform(dummy_x)
        sample_score = model.score_samples(dummy_scaled)[0]
        logger.info(
            "ML Artifact Verification Passed: model.joblib verified with %d features %s (sample anomaly score: %.4f)",
            len(features), features, float(sample_score)
        )
        return True
    except Exception as e:
        logger.error("ML Artifact Startup Verification Failed: %s", e, exc_info=True)
        if SAFEHER_ENV in ("production", "prod"):
            raise RuntimeError(f"Fatal Startup Error: ML model verification failed in production: {e}")
        return False

def movement_anomaly_score(sensor: Optional[SensorReading]) -> float:
    if sensor is None:
        return 0.0
    bundle = get_ml_bundle()
    model, scaler, features = bundle["model"], bundle["scaler"], bundle["features"]
    x = np.array([[getattr(sensor, f) for f in features]])
    x_scaled = scaler.transform(x)
    score = -model.score_samples(x_scaled)[0]
    return float(1 / (1 + np.exp(-4 * (score - 0.5))))

# ---------------------------------------------------------------------------
# Risk engine — combines behavioral profile + location risk + time + motion
# ---------------------------------------------------------------------------
def assess_risk(db: Session, user: User, ctx: RiskContextIn) -> RiskAssessmentOut:
    hour = ctx.hour if ctx.hour is not None else datetime.utcnow().hour

    # User ownership validation for journey (prevent cross-user journey inspection)
    is_journey_active = False
    route_dev_m = 0.0
    if ctx.journey_id:
        journey = db.query(Journey).filter(Journey.id == ctx.journey_id).first()
        if journey:
            if journey.owner_id != user.id:
                raise HTTPException(status_code=403, detail="Forbidden: Cannot access journey belonging to another user")
            if journey.status == "active":
                is_journey_active = True
                dist_to_dest = haversine_m(ctx.lat, ctx.lng, journey.dest_lat, journey.dest_lng)
                straight = haversine_m(journey.origin_lat, journey.origin_lng, journey.dest_lat, journey.dest_lng)
                excess = max(0.0, dist_to_dest - straight)
                route_dev_m = excess

    # Geospatial context: nearest risk zone
    zones = db.query(RiskZone).all()
    nearest_zone_dist = 99999.0
    nearest_zone_score = 0.0
    is_inside_zone = False
    for z in zones:
        d = haversine_m(ctx.lat, ctx.lng, z.lat, z.lng)
        if d < nearest_zone_dist:
            nearest_zone_dist = d
            nearest_zone_score = z.risk_score
        if d <= z.radius_m:
            is_inside_zone = True

    # User-specific frequent places
    places = db.query(FrequentPlace).filter(FrequentPlace.owner_id == user.id).all()
    nearest_place_dist = 99999.0
    typical = False
    for p in places:
        d = haversine_m(ctx.lat, ctx.lng, p.lat, p.lng)
        if d < nearest_place_dist:
            nearest_place_dist = d
        if p.typical_hour_start <= hour <= p.typical_hour_end:
            typical = True
    in_known_place = nearest_place_dist <= 150.0

    # Permission and user preference gating
    voice_setting = db.query(UserVoiceSetting).filter(UserVoiceSetting.user_id == user.id).first()
    voice_opted_in = voice_setting.enabled if voice_setting else False
    audio_approved = bool(ctx.permission_audio and voice_opted_in)

    # Multi-signal Explainable Risk Scorer with Safe Optional Personalization
    from explainable_risk_scorer import ExplainableRiskScorer, RiskScoringInput
    from personalized_risk_scorer import (
        PersonalizedRiskScorer, UserPersonalizationProfile,
        RobustBaselineStats, PersonalBaselineManager
    )

    # Load user's personalization profile if opted-in
    pers_setting = db.query(UserPersonalizationSetting).filter(UserPersonalizationSetting.user_id == user.id).first()
    pers_profile = None
    if pers_setting:
        try:
            b_stats = RobustBaselineStats.from_dict(json.loads(pers_setting.baseline_stats_json or "{}"))
        except Exception:
            b_stats = RobustBaselineStats()
        pers_profile = UserPersonalizationProfile(
            user_id=user.id,
            enabled=pers_setting.enabled,
            consent_given=pers_setting.consent_given,
            consent_timestamp=pers_setting.consent_timestamp.isoformat() if pers_setting.consent_timestamp else None,
            data_policy_version=pers_setting.data_policy_version,
            observation_count=pers_setting.observation_count,
            active_days=pers_setting.active_days,
            status=pers_setting.status,
            confidence_score=pers_setting.confidence_score,
            baseline_stats=b_stats,
            updated_at=pers_setting.updated_at.isoformat() if pers_setting.updated_at else None
        )
        pers_profile.refresh_status_and_confidence()

    scorer = PersonalizedRiskScorer()
    scoring_inp = RiskScoringInput(
        lat=ctx.lat if ctx.permission_location else None,
        lng=ctx.lng if ctx.permission_location else None,
        permission_location=ctx.permission_location,
        permission_motion=ctx.permission_motion,
        permission_audio=audio_approved,
        hour_of_day=hour,
        stationary_seconds=ctx.stationary_seconds,
        speed_mps=1.4,
        accel_mag=ctx.sensor.accel_mag if (ctx.sensor and ctx.permission_motion) else None,
        jerk=ctx.sensor.jerk if (ctx.sensor and ctx.permission_motion) else None,
        gyro_mag=ctx.sensor.gyro_mag if (ctx.sensor and ctx.permission_motion) else None,
        step_freq=ctx.sensor.step_freq if (ctx.sensor and ctx.permission_motion) else None,
        nearest_risk_zone_dist_m=nearest_zone_dist if zones else 1500.0,
        is_inside_risk_zone=is_inside_zone,
        risk_zone_score=nearest_zone_score if zones else 0.5,
        dist_to_frequent_place_m=nearest_place_dist if places else 1000.0,
        is_in_frequent_place=in_known_place,
        is_typical_hour_for_user=typical,
        is_journey_active=is_journey_active,
        route_deviation_m=route_dev_m,
        timestamp=ctx.timestamp or datetime.utcnow(),
        voice_distress_detected=ctx.voice_distress_detected if audio_approved else False,
        voice_distress_confidence=ctx.voice_distress_confidence if audio_approved else 0.0,
        voice_distress_phrase=ctx.voice_distress_phrase if audio_approved else None,
        voice_acoustic_stress=ctx.voice_acoustic_stress if audio_approved else 0.0
    )
    eval_ts = ctx.timestamp or datetime.utcnow()
    res = scorer.score(scoring_inp, profile=pers_profile)

    # If personalization is consented, update baseline with safe outlier rejection
    if pers_profile and pers_setting and pers_profile.enabled and pers_profile.consent_given:
        accepted = PersonalBaselineManager.update_profile_with_observation(
            pers_profile, scoring_inp, res.risk_score, eval_ts
        )
        if accepted:
            pers_setting.observation_count = pers_profile.observation_count
            pers_setting.active_days = pers_profile.active_days
            pers_setting.status = pers_profile.status
            pers_setting.confidence_score = pers_profile.confidence_score
            pers_setting.baseline_stats_json = json.dumps(pers_profile.baseline_stats.to_dict())
            pers_setting.updated_at = datetime.utcnow()
            db.commit()

    # Assemble standard factors for API/client backward compatibility
    factors: List[RiskFactor] = [
        RiskFactor(
            name="Movement anomaly",
            value=round(res.raw_domain_scores.get("kinematic_score", 0.0), 2),
            level=level_from_score(res.raw_domain_scores.get("kinematic_score", 0.0))
        ),
        RiskFactor(
            name="Location risk",
            value=round(res.raw_domain_scores.get("location_score", 0.0), 2),
            level=level_from_score(res.raw_domain_scores.get("location_score", 0.0))
        ),
        RiskFactor(
            name="Unusual time",
            value=round(res.raw_domain_scores.get("temporal_score", 0.0), 2),
            level=level_from_score(res.raw_domain_scores.get("temporal_score", 0.0))
        ),
        RiskFactor(
            name="Route deviation",
            value=round(res.raw_domain_scores.get("journey_score", 0.0), 2),
            level=level_from_score(res.raw_domain_scores.get("journey_score", 0.0))
        ),
        RiskFactor(
            name="Prolonged inactivity",
            value=round(min(1.0, ctx.stationary_seconds / 120.0), 2),
            level=level_from_score(min(1.0, ctx.stationary_seconds / 120.0))
        )
    ]

    for f in res.contributing_factors:
        if f.factor_id == "voice_distress_indicator":
            factors.append(RiskFactor(
                name="Voice distress",
                value=round(f.normalized_score, 2),
                level=f.severity
            ))

    # Incident logging for time-stamped history and risk-trend audit
    dq_dict = res.data_quality.to_dict() if hasattr(res.data_quality, "to_dict") else {}
    factors_data = [f.to_dict() for f in res.contributing_factors]

    db.add(Incident(
        owner_id=user.id,
        kind="risk_assessment",
        risk_level=res.legacy_level,
        risk_score=res.risk_score,
        factors_json=json.dumps(factors_data),
        lat=ctx.lat,
        lng=ctx.lng,
        timestamp=eval_ts,
        is_confirmed_incident=False,
        journey_id=ctx.journey_id,
        data_quality_json=json.dumps(dq_dict),
        safety_disclaimer=res.safety_disclaimer
    ))
    db.commit()

    dq_out = DataQualityOut(
        status=res.data_quality.status,
        confidence_score=res.data_quality.confidence_score,
        missing_fields=res.data_quality.missing_fields,
        stale_fields=res.data_quality.stale_fields,
        notes=res.data_quality.notes
    )

    return RiskAssessmentOut(
        risk_score=res.risk_score,
        risk_level=res.legacy_level,
        risk_category=res.risk_category,
        factors=factors,
        explanation=res.summary_explanation,
        should_escalate=res.should_escalate,
        countdown_seconds=res.countdown_seconds,
        assessment_timestamp=res.scoring_timestamp,
        data_quality=dq_out,
        mitigating_factors=res.mitigating_factors,
        escalating_factors=res.escalating_factors,
        safety_disclaimer=res.safety_disclaimer,
        population_risk_score=res.population_risk_score,
        population_risk_level=res.population_risk_level,
        personalized_anomaly_score=res.personalized_anomaly_score,
        personalized_anomaly_level=res.personalized_anomaly_level,
        personalization_status=res.personalization_status,
        personalization_confidence=res.personalization_confidence,
        is_routine_deviation=res.is_routine_deviation,
        routine_deviation_explanation=res.routine_deviation_explanation
    )

# ---------------------------------------------------------------------------
# App & Middleware
# ---------------------------------------------------------------------------
ALLOWED_ORIGINS_ENV = os.getenv("SAFEHER_ALLOWED_ORIGINS")
if ALLOWED_ORIGINS_ENV:
    ALLOWED_ORIGINS = [o.strip() for o in ALLOWED_ORIGINS_ENV.split(",") if o.strip()]
elif os.getenv("SAFEHER_ALLOW_ALL_ORIGINS", "false").lower() in ("true", "1") or SAFEHER_ENV != "production":
    ALLOWED_ORIGINS = ["*"]
else:
    ALLOWED_ORIGINS = ["http://localhost:3000", "http://127.0.0.1:8000", "http://localhost:8000"]

app = FastAPI(title="SafeHer+ API", version="2.0.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=ALLOWED_ORIGINS,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

@app.exception_handler(Exception)
async def unhandled_exception_handler(request: Request, exc: Exception):
    # Log detailed traceback internally but return sanitized client response
    logger.error(f"Internal server error processing {request.method} {request.url.path}: {exc}", exc_info=True)
    return JSONResponse(
        status_code=500,
        content={"detail": "Internal server error. The request could not be processed."}
    )

@app.on_event("startup")
def on_app_startup():
    logger.info("Starting SafeHer+ API Server [Environment: %s]", SAFEHER_ENV)
    ensure_columns()
    seed_risk_zones()
    verify_ml_artifacts_on_startup()

@app.get("/health")
def health_check(db: Session = Depends(get_db)):
    """Production health check validating API responsiveness, database connectivity, and ML model runtime."""
    db_status = "connected"
    try:
        db.execute(text("SELECT 1"))
    except Exception as e:
        logger.error(f"Health check DB probe error: {e}")
        db_status = "error"

    ml_status = "ready"
    try:
        bundle = get_ml_bundle()
        if not bundle or "model" not in bundle:
            ml_status = "degraded"
    except Exception as e:
        logger.error(f"Health check ML probe error: {e}")
        ml_status = "unavailable"

    is_healthy = db_status == "connected" and ml_status == "ready"
    return JSONResponse(
        status_code=200 if is_healthy else 503,
        content={
            "status": "healthy" if is_healthy else "degraded",
            "database": db_status,
            "model_runtime": ml_status,
            "version": "2.0.0",
            "environment": SAFEHER_ENV,
            "timestamp": datetime.utcnow().isoformat() + "Z"
        }
    )

@app.get("/")
def root():
    return {"status": "ok", "service": "SafeHer+ API", "docs": "/docs", "frontend": "/app"}

@app.get("/app")
@app.get("/demo")
def get_web_dashboard():
    demo_file = os.path.join(os.path.dirname(os.path.dirname(__file__)), "demo", "safeher_app.html")
    if os.path.exists(demo_file):
        return FileResponse(demo_file, media_type="text/html")
    raise HTTPException(404, "Demo dashboard file not found")

@app.get("/api/iplocate")
def iplocate():
    """Resolve this client's public IP to a city-level lat/lng. Used by the web
    app on desktops where the OS has no geolocation service. The call is made
    server-side, so it is free of browser CORS constraints."""
    try:
        req = urllib.request.Request(
            "http://ip-api.com/json/?fields=status,lat,lon,city,query",
            headers={"User-Agent": "SafeHer-dev/2.0", "Accept": "application/json"})
        with urllib.request.urlopen(req, timeout=6) as r:
            d = json.load(r)
        if d.get("status") == "success":
            return {"status": "ok", "lat": d["lat"], "lng": d["lon"],
                    "city": d.get("city"), "ip": d.get("query"), "source": "ip-api"}
        return {"status": "error", "detail": d.get("message", "no fix")}
    except Exception as e:  # pragma: no cover - defensive; caller falls back
        return {"status": "error", "detail": str(e)}

# ---- auth ----
@app.post("/auth/register", response_model=Token)
def register(payload: UserCreate, request: Request, db: Session = Depends(get_db)):
    client_ip = request.client.host if request.client else "unknown"
    allowed, retry_after = rate_limiter.is_allowed(f"reg_{client_ip}", max_requests=AUTH_RATE_LIMIT, window_seconds=60.0)
    if not allowed:
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail=f"Too many registration attempts. Please wait {retry_after} seconds before trying again.",
            headers={"Retry-After": str(retry_after)}
        )
    if db.query(User).filter(User.email == payload.email).first():
        raise HTTPException(400, "Email already registered")
    user = User(name=payload.name, email=payload.email, hashed_password=pwd_context.hash(payload.password))
    db.add(user); db.commit(); db.refresh(user)
    return Token(access_token=create_access_token({"sub": user.email}))

@app.post("/auth/login", response_model=Token)
def login(form: OAuth2PasswordRequestForm = Depends(), request: Request = None, db: Session = Depends(get_db)):
    client_ip = request.client.host if (request and request.client) else "unknown"
    rate_key = f"login_{client_ip}_{form.username.strip().lower()}"
    allowed, retry_after = rate_limiter.is_allowed(rate_key, max_requests=AUTH_RATE_LIMIT, window_seconds=60.0)
    if not allowed:
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail=f"Too many login attempts. Please wait {retry_after} seconds before trying again.",
            headers={"Retry-After": str(retry_after)}
        )
    user = db.query(User).filter(User.email == form.username).first()
    if not user or not pwd_context.verify(form.password, user.hashed_password):
        raise HTTPException(401, "Incorrect email or password")
    return Token(access_token=create_access_token({"sub": user.email}))

@app.get("/auth/me", response_model=UserOut)
@app.get("/users/me", response_model=UserOut)
def get_current_user_profile(user: User = Depends(get_current_user)):
    return user

# ---- contacts & emergency dispatch preferences ----
CONTACT_PRIVACY_NOTICE = (
    "SafeHer+ Emergency Contacts Privacy Notice (v1.0): "
    "1) Contacts are strictly scoped to your authenticated account and cached locally on-device for offline SOS access. "
    "2) Emergency calls and SMS/location dispatches occur only during confirmed SOS alerts or active sharing modes you enable. "
    "3) Location sharing can be restricted to Emergencies Only or Active Journeys at any time. "
    "4) Testing your contact configuration runs a non-alerting dry run without contacting anyone."
)
ALLOWED_LOCATION_SHARING_MODES = {"EMERGENCY_ONLY", "ACTIVE_JOURNEY", "LIVE_CONTINUOUS"}


def _normalize_and_validate_contact(
    name: str,
    phone: str,
    country_code: Optional[str],
    relationship: str,
    priority: int,
) -> Tuple[str, str, str, str, str, int]:
    """Validate contact fields and return (clean_name, clean_cc, clean_phone, e164, clean_rel, priority)."""
    clean_name = (name or "").strip()
    if not (1 <= len(clean_name) <= 80):
        raise HTTPException(422, "Contact name must be between 1 and 80 characters")

    raw_phone = re.sub(r"[\s\-().]", "", (phone or "").strip())
    raw_cc = re.sub(r"[\s\-()]", "", (country_code or "").strip())

    if not raw_phone:
        raise HTTPException(422, "Phone number is required")

    if raw_cc:
        if not re.match(r"^\+\d{1,4}$", raw_cc):
            raise HTTPException(422, "Country code must start with '+' followed by 1 to 4 digits (e.g. +91, +1)")
        if raw_phone.startswith("+"):
            if not raw_phone.startswith(raw_cc):
                raise HTTPException(422, "Phone number country prefix does not match selected country code")
            local_digits = raw_phone[len(raw_cc):]
        else:
            local_digits = raw_phone
        if not re.match(r"^\d{7,12}$", local_digits):
            raise HTTPException(422, "Phone number must contain 7 to 12 digits (excluding country code)")
        e164 = f"{raw_cc}{local_digits}"
    else:
        if raw_phone.startswith("+"):
            digits = raw_phone[1:]
            if not re.match(r"^\d{8,15}$", digits):
                raise HTTPException(422, "International phone number must be E.164 (+ and 8 to 15 digits)")
            # Infer standard country code length when omitted
            if digits.startswith("1") and len(digits) == 11:
                raw_cc, local_digits = "+1", digits[1:]
            elif len(digits) >= 12:
                cc_len = len(digits) - 10
                raw_cc, local_digits = f"+{digits[:cc_len]}", digits[cc_len:]
            else:
                raw_cc, local_digits = f"+{digits[:2]}", digits[2:]
            e164 = f"+{digits}"
        else:
            if not re.match(r"^\d{7,12}$", raw_phone):
                raise HTTPException(422, "Phone number must contain 7 to 12 digits")
            raw_cc = "+91"
            local_digits = raw_phone
            e164 = f"{raw_cc}{local_digits}"

    if len(set(local_digits)) == 1 and local_digits[0] == "0":
        raise HTTPException(422, "Invalid phone number")

    clean_rel = (relationship or "Family").strip()
    if not clean_rel or len(clean_rel) > 40:
        clean_rel = "Family"

    if not (1 <= int(priority) <= 10):
        raise HTTPException(422, "Priority must be between 1 (highest) and 10")

    return clean_name, raw_cc, local_digits, e164, clean_rel, int(priority)


def _get_or_create_contact_settings(db: Session, user: User) -> UserEmergencyContactSetting:
    s = db.query(UserEmergencyContactSetting).filter(UserEmergencyContactSetting.user_id == user.id).first()
    if not s:
        s = UserEmergencyContactSetting(user_id=user.id)
        db.add(s)
        db.commit()
        db.refresh(s)
    return s


def _settings_to_out(s: UserEmergencyContactSetting) -> EmergencyContactSettingsOut:
    return EmergencyContactSettingsOut(
        emergency_calling_enabled=bool(s.emergency_calling_enabled),
        call_priority_only=bool(s.call_priority_only),
        call_confirmation_required=bool(s.call_confirmation_required),
        location_sharing_enabled=bool(s.location_sharing_enabled),
        location_sharing_mode=s.location_sharing_mode or "EMERGENCY_ONLY",
        include_live_tracking_link=bool(s.include_live_tracking_link),
        consent_accepted=bool(s.consent_accepted),
        consent_timestamp=s.consent_timestamp,
        privacy_policy_version=s.privacy_policy_version or "1.0.0",
        privacy_notice=CONTACT_PRIVACY_NOTICE,
    )


@app.get("/contacts", response_model=List[ContactOut])
def list_contacts(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    return (
        db.query(Contact)
        .filter(Contact.owner_id == user.id)
        .order_by(Contact.priority.asc(), Contact.id.asc())
        .all()
    )


@app.post("/contacts", response_model=ContactOut)
def add_contact(payload: ContactIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    clean_name, cc, local_phone, e164, rel, prio = _normalize_and_validate_contact(
        payload.name, payload.phone, payload.country_code, payload.relationship, payload.priority
    )
    existing_contacts = db.query(Contact).filter(Contact.owner_id == user.id).all()
    for ex in existing_contacts:
        ex_norm = ex.phone_normalized or re.sub(r"[\s\-().]", "", ex.phone or "")
        if ex_norm == e164:
            raise HTTPException(409, f"Duplicate emergency contact: {e164} is already saved")

    c = Contact(
        name=clean_name,
        country_code=cc,
        phone=local_phone,
        phone_normalized=e164,
        relationship=rel,
        priority=prio,
        is_selected=bool(payload.is_selected),
        updated_at=datetime.utcnow(),
        owner_id=user.id,
    )
    db.add(c)
    db.commit()
    db.refresh(c)
    return c


@app.put("/contacts/selection", response_model=List[ContactOut])
def update_contact_selection(payload: ContactSelectionIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    contacts = db.query(Contact).filter(Contact.owner_id == user.id).order_by(Contact.priority.asc(), Contact.id.asc()).all()
    owned_ids = {c.id for c in contacts}
    requested = set(payload.selected_ids)
    unknown = requested - owned_ids
    if unknown:
        raise HTTPException(404, f"Contact ID(s) not found: {sorted(unknown)}")
    for c in contacts:
        c.is_selected = c.id in requested
        c.updated_at = datetime.utcnow()
    db.commit()
    for c in contacts:
        db.refresh(c)
    return contacts


@app.get("/contacts/settings", response_model=EmergencyContactSettingsOut)
def get_contact_settings(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    s = _get_or_create_contact_settings(db, user)
    return _settings_to_out(s)


@app.put("/contacts/settings", response_model=EmergencyContactSettingsOut)
def update_contact_settings(payload: EmergencyContactSettingsIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    s = _get_or_create_contact_settings(db, user)
    if payload.location_sharing_mode is not None:
        mode = payload.location_sharing_mode.strip().upper()
        if mode not in ALLOWED_LOCATION_SHARING_MODES:
            raise HTTPException(422, f"location_sharing_mode must be one of {sorted(ALLOWED_LOCATION_SHARING_MODES)}")
        s.location_sharing_mode = mode
    if payload.emergency_calling_enabled is not None:
        s.emergency_calling_enabled = payload.emergency_calling_enabled
    if payload.call_priority_only is not None:
        s.call_priority_only = payload.call_priority_only
    if payload.call_confirmation_required is not None:
        s.call_confirmation_required = payload.call_confirmation_required
    if payload.location_sharing_enabled is not None:
        s.location_sharing_enabled = payload.location_sharing_enabled
    if payload.include_live_tracking_link is not None:
        s.include_live_tracking_link = payload.include_live_tracking_link
    if payload.consent_accepted is not None:
        s.consent_accepted = payload.consent_accepted
        if payload.consent_accepted and s.consent_timestamp is None:
            s.consent_timestamp = datetime.utcnow()
        elif not payload.consent_accepted:
            s.consent_timestamp = None
    s.updated_at = datetime.utcnow()
    db.commit()
    db.refresh(s)
    return _settings_to_out(s)


@app.post("/contacts/test")
def test_emergency_contacts_dry_run(
    payload: Optional[ContactTestIn] = None,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db),
):
    """Dry-run contact configuration check. Never sends real SMS/calls or creates SOS alerts."""
    contacts = (
        db.query(Contact)
        .filter(Contact.owner_id == user.id)
        .order_by(Contact.priority.asc(), Contact.id.asc())
        .all()
    )
    selected = [c for c in contacts if c.is_selected]
    settings = _get_or_create_contact_settings(db, user)

    warnings: List[str] = []
    if not contacts:
        warnings.append("No emergency contacts saved yet.")
    elif not selected:
        warnings.append("Contacts exist, but none are selected for active SOS dispatch.")
    if not settings.consent_accepted:
        warnings.append("User privacy & emergency-dispatch consent has not been accepted yet.")

    sample_lat = payload.lat if (payload and payload.lat is not None) else 18.5204
    sample_lng = payload.lng if (payload and payload.lng is not None) else 73.8567
    include_loc = bool(settings.location_sharing_enabled and settings.include_live_tracking_link and (payload is None or payload.include_sample_location))

    if include_loc:
        loc_text = f"https://www.openstreetmap.org/?mlat={sample_lat:.5f}&mlon={sample_lng:.5f}"
    else:
        loc_text = "[Location sharing disabled by user preference]"

    simulated_preview = f"[DRY RUN TEST - NO REAL ALERT SENT] SafeHer+ safety check from {user.name}: {loc_text}"

    recipients = []
    for c in selected:
        e164 = c.phone_normalized or f"{c.country_code or '+91'}{c.phone}"
        recipients.append({
            "id": c.id,
            "name": c.name,
            "phone_normalized": e164,
            "relationship": c.relationship,
            "priority": c.priority,
            "would_receive_sms": True,
            "would_receive_call": bool(settings.emergency_calling_enabled and (not settings.call_priority_only or c == selected[0])),
        })

    return {
        "is_dry_run": True,
        "real_alert_sent": False,
        "status": "DRY_RUN_READY" if selected else "NO_CONTACTS_SELECTED",
        "total_contacts": len(contacts),
        "selected_count": len(selected),
        "primary_contact": recipients[0] if recipients else None,
        "tested_contacts": recipients,
        "emergency_calling_enabled": bool(settings.emergency_calling_enabled),
        "location_sharing_enabled": bool(settings.location_sharing_enabled),
        "location_sharing_mode": settings.location_sharing_mode,
        "consent_accepted": bool(settings.consent_accepted),
        "simulated_message_preview": simulated_preview,
        "warnings": warnings,
    }


@app.put("/contacts/{contact_id}", response_model=ContactOut)
def update_contact(contact_id: int, payload: ContactIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    # Verify ownership before validating fields so cross-user access returns 404
    c = db.query(Contact).filter(Contact.id == contact_id, Contact.owner_id == user.id).first()
    if not c:
        raise HTTPException(404, "Contact not found")

    clean_name, cc, local_phone, e164, rel, prio = _normalize_and_validate_contact(
        payload.name, payload.phone, payload.country_code, payload.relationship, payload.priority
    )
    others = db.query(Contact).filter(Contact.owner_id == user.id, Contact.id != contact_id).all()
    for ex in others:
        ex_norm = ex.phone_normalized or re.sub(r"[\s\-().]", "", ex.phone or "")
        if ex_norm == e164:
            raise HTTPException(409, f"Duplicate emergency contact: {e164} already belongs to {ex.name}")

    c.name = clean_name
    c.country_code = cc
    c.phone = local_phone
    c.phone_normalized = e164
    c.relationship = rel
    c.priority = prio
    c.is_selected = bool(payload.is_selected)
    c.updated_at = datetime.utcnow()
    db.commit()
    db.refresh(c)
    return c


@app.delete("/contacts/{contact_id}")
def delete_contact(contact_id: int, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    c = db.query(Contact).filter(Contact.id == contact_id, Contact.owner_id == user.id).first()
    if not c:
        raise HTTPException(404, "Contact not found")
    db.delete(c)
    db.commit()
    return {"deleted": contact_id}

# ---- real-time emergency location sharing helpers & endpoints ----
def build_google_maps_url(lat: Optional[float], lng: Optional[float]) -> Optional[str]:
    if lat is None or lng is None or not _is_valid_coordinate_pair(lat, lng):
        return None
    return f"https://www.google.com/maps/search/?api=1&query={lat:.6f},{lng:.6f}"


def _is_valid_coordinate_pair(lat: Optional[float], lng: Optional[float]) -> bool:
    if lat is None or lng is None:
        return False
    if math.isnan(lat) or math.isnan(lng) or math.isinf(lat) or math.isinf(lng):
        return False
    if not (-90.0 <= lat <= 90.0 and -180.0 <= lng <= 180.0):
        return False
    # Reject uninitialized 0,0 fixes
    if abs(lat) < 1e-6 and abs(lng) < 1e-6:
        return False
    return True


def _hash_tracking_token(raw_token: str) -> str:
    return hashlib.sha256((raw_token or "").encode("utf-8")).hexdigest()


def _resolve_public_base_url(request: Optional[Request]) -> str:
    if PUBLIC_BASE_URL:
        return PUBLIC_BASE_URL
    if request is not None:
        return str(request.base_url).rstrip("/")
    return ""


def _sync_session_expiry(db: Session, session_obj: EmergencyLocationSession) -> str:
    if session_obj.status == "active" and session_obj.expires_at <= datetime.utcnow():
        session_obj.status = "expired"
        session_obj.resolved_at = session_obj.expires_at
        db.commit()
    return session_obj.status


def _apply_location_to_session(
    session_obj: EmergencyLocationSession,
    lat: float,
    lng: float,
    accuracy_m: Optional[float],
    speed_mps: float,
    ts: datetime,
) -> None:
    if session_obj.last_location_at is None or ts >= session_obj.last_location_at:
        session_obj.last_lat = lat
        session_obj.last_lng = lng
        session_obj.last_accuracy_m = accuracy_m
        session_obj.last_speed_mps = speed_mps
        session_obj.last_location_at = ts

    try:
        trail = json.loads(session_obj.recent_trail_json or "[]")
        if not isinstance(trail, list):
            trail = []
    except Exception:
        trail = []

    trail.append({
        "lat": round(float(lat), 6),
        "lng": round(float(lng), 6),
        "accuracy_m": round(float(accuracy_m), 1) if accuracy_m is not None else None,
        "timestamp": ts.isoformat() + "Z",
    })
    # Keep chronologically sorted and capped at latest 25 fixes
    trail = sorted(trail, key=lambda item: item.get("timestamp", ""))[-25:]
    session_obj.recent_trail_json = json.dumps(trail)


def _create_sharing_session(
    db: Session,
    user: User,
    sos_alert_id: Optional[int],
    duration_minutes: int,
    update_interval_seconds: int,
    reason: str,
    lat: Optional[float],
    lng: Optional[float],
    accuracy_m: Optional[float] = None,
    speed_mps: float = 0.0,
) -> Tuple[EmergencyLocationSession, str]:
    now = datetime.utcnow()
    raw_token = secrets.token_urlsafe(32)
    public_id = f"sh_{secrets.token_urlsafe(12)}"
    session_obj = EmergencyLocationSession(
        owner_id=user.id,
        sos_alert_id=sos_alert_id,
        public_id=public_id,
        token_hash=_hash_tracking_token(raw_token),
        status="active",
        reason=(reason or "emergency_sos")[:60],
        update_interval_seconds=max(5, min(120, int(update_interval_seconds))),
        created_at=now,
        expires_at=now + timedelta(minutes=max(5, min(480, int(duration_minutes)))),
    )
    if _is_valid_coordinate_pair(lat, lng):
        _apply_location_to_session(session_obj, float(lat), float(lng), accuracy_m, speed_mps, now)
    db.add(session_obj)
    db.commit()
    db.refresh(session_obj)
    return session_obj, raw_token


def _stop_user_sharing_sessions(
    db: Session,
    user_id: int,
    resolution_status: str = "stopped",
    sos_alert_id: Optional[int] = None,
) -> int:
    allowed = {"stopped", "resolved", "revoked"}
    final_status = resolution_status if resolution_status in allowed else "stopped"
    now = datetime.utcnow()
    q = db.query(EmergencyLocationSession).filter(
        EmergencyLocationSession.owner_id == user_id,
        EmergencyLocationSession.status == "active",
    )
    if sos_alert_id is not None:
        q = q.filter(EmergencyLocationSession.sos_alert_id == sos_alert_id)
    sessions = q.all()
    for s in sessions:
        s.status = final_status
        if final_status == "revoked":
            s.revoked_at = now
        else:
            s.resolved_at = now
    return len(sessions)


def _session_to_out(
    session_obj: EmergencyLocationSession,
    raw_token: Optional[str] = None,
    base_url: str = "",
) -> LocationShareSessionOut:
    tracking_url = None
    if raw_token:
        tracking_url = f"{base_url}/track/{raw_token}" if base_url else f"/track/{raw_token}"
    return LocationShareSessionOut(
        session_public_id=session_obj.public_id,
        status=session_obj.status,
        reason=session_obj.reason,
        update_interval_seconds=session_obj.update_interval_seconds,
        created_at=session_obj.created_at,
        expires_at=session_obj.expires_at,
        tracking_token=raw_token,
        tracking_url=tracking_url,
        google_maps_url=build_google_maps_url(session_obj.last_lat, session_obj.last_lng),
        last_lat=session_obj.last_lat,
        last_lng=session_obj.last_lng,
        last_accuracy_m=session_obj.last_accuracy_m,
        last_location_at=session_obj.last_location_at,
    )


@app.post("/location/share/start", response_model=LocationShareSessionOut)
def start_location_sharing(
    payload: LocationShareStartIn,
    request: Request,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db),
):
    contact_settings = _get_or_create_contact_settings(db, user)
    if not contact_settings.location_sharing_enabled:
        raise HTTPException(403, "Emergency location sharing is disabled in your privacy settings")

    if payload.lat is not None and payload.lng is not None and not _is_valid_coordinate_pair(payload.lat, payload.lng):
        raise HTTPException(422, "Invalid initial location coordinates")

    session_obj, raw_token = _create_sharing_session(
        db=db,
        user=user,
        sos_alert_id=payload.sos_alert_id,
        duration_minutes=payload.duration_minutes,
        update_interval_seconds=payload.update_interval_seconds,
        reason=payload.reason,
        lat=payload.lat,
        lng=payload.lng,
        accuracy_m=payload.accuracy_m,
        speed_mps=payload.speed_mps,
    )
    if _is_valid_coordinate_pair(payload.lat, payload.lng):
        db.add(LocationPing(
            lat=float(payload.lat),
            lng=float(payload.lng),
            accuracy_m=payload.accuracy_m,
            speed_mps=payload.speed_mps,
            sharing_session_id=session_obj.id,
            owner_id=user.id,
        ))
        db.commit()
    return _session_to_out(session_obj, raw_token=raw_token, base_url=_resolve_public_base_url(request))


@app.get("/location/share/active", response_model=LocationShareStatusOut)
def get_active_location_sharing(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    sessions = (
        db.query(EmergencyLocationSession)
        .filter(
            EmergencyLocationSession.owner_id == user.id,
            EmergencyLocationSession.status == "active",
        )
        .order_by(EmergencyLocationSession.created_at.desc())
        .all()
    )
    for s in sessions:
        if _sync_session_expiry(db, s) == "active":
            return LocationShareStatusOut(active=True, session=_session_to_out(s))
    return LocationShareStatusOut(active=False, session=None)


@app.post("/location/share/update", response_model=LocationShareUpdateOut)
def update_shared_location(
    payload: LocationShareUpdateIn,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db),
):
    now = datetime.utcnow()
    if not _is_valid_coordinate_pair(payload.lat, payload.lng):
        raise HTTPException(422, "Invalid GPS coordinates")

    q = db.query(EmergencyLocationSession).filter(EmergencyLocationSession.owner_id == user.id)
    if payload.session_public_id:
        session_obj = q.filter(EmergencyLocationSession.public_id == payload.session_public_id).first()
    else:
        session_obj = q.filter(EmergencyLocationSession.status == "active").order_by(EmergencyLocationSession.created_at.desc()).first()

    if not session_obj:
        return LocationShareUpdateOut(
            accepted=False,
            session_active=False,
            status="not_found",
            warning="No active emergency sharing session found",
            timestamp=now,
        )

    current_status = _sync_session_expiry(db, session_obj)
    if current_status != "active":
        return LocationShareUpdateOut(
            accepted=False,
            session_active=False,
            status=current_status,
            session_public_id=session_obj.public_id,
            warning=f"Sharing session is {current_status}; automatic updates should stop",
            timestamp=now,
        )

    if payload.reject_inaccurate and payload.accuracy_m is not None and payload.accuracy_m > MAX_ACCEPTABLE_LOCATION_ACCURACY_M:
        return LocationShareUpdateOut(
            accepted=False,
            session_active=True,
            status="active",
            session_public_id=session_obj.public_id,
            google_maps_url=build_google_maps_url(session_obj.last_lat, session_obj.last_lng),
            warning=f"Location fix ignored due to poor accuracy ({payload.accuracy_m:.1f}m > {MAX_ACCEPTABLE_LOCATION_ACCURACY_M:.0f}m)",
            timestamp=now,
        )

    if payload.client_id:
        dup = db.query(LocationPing).filter(
            LocationPing.owner_id == user.id,
            LocationPing.client_id == payload.client_id,
        ).first()
        if dup:
            return LocationShareUpdateOut(
                accepted=True,
                session_active=True,
                status="active",
                session_public_id=session_obj.public_id,
                google_maps_url=build_google_maps_url(session_obj.last_lat, session_obj.last_lng),
                timestamp=dup.timestamp,
            )

    fix_ts = payload.timestamp or now
    ping = LocationPing(
        client_id=payload.client_id,
        lat=payload.lat,
        lng=payload.lng,
        accuracy_m=payload.accuracy_m,
        speed_mps=payload.speed_mps,
        was_offline=payload.was_offline,
        timestamp=fix_ts,
        sharing_session_id=session_obj.id,
        owner_id=user.id,
    )
    db.add(ping)
    _apply_location_to_session(session_obj, payload.lat, payload.lng, payload.accuracy_m, payload.speed_mps, fix_ts)
    db.commit()
    return LocationShareUpdateOut(
        accepted=True,
        session_active=True,
        status="active",
        session_public_id=session_obj.public_id,
        google_maps_url=build_google_maps_url(payload.lat, payload.lng),
        timestamp=fix_ts,
    )


@app.post("/location/share/stop")
def stop_location_sharing(
    payload: LocationShareStopIn,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db),
):
    allowed = {"stopped", "resolved", "revoked"}
    final_status = payload.resolution_status if payload.resolution_status in allowed else "stopped"
    now = datetime.utcnow()
    q = db.query(EmergencyLocationSession).filter(EmergencyLocationSession.owner_id == user.id)
    if payload.session_public_id:
        s = q.filter(EmergencyLocationSession.public_id == payload.session_public_id).first()
        if not s:
            raise HTTPException(404, "Sharing session not found")
        s.status = final_status
        if final_status == "revoked":
            s.revoked_at = now
        else:
            s.resolved_at = now
        db.commit()
        return {"stopped": True, "session_public_id": s.public_id, "status": s.status}

    count = _stop_user_sharing_sessions(db, user.id, resolution_status=final_status)
    db.commit()
    return {"stopped": True, "stopped_sessions": count, "status": final_status}


@app.post("/location/share/{session_public_id}/revoke")
def revoke_location_sharing_link(
    session_public_id: str,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db),
):
    s = (
        db.query(EmergencyLocationSession)
        .filter(
            EmergencyLocationSession.owner_id == user.id,
            EmergencyLocationSession.public_id == session_public_id,
        )
        .first()
    )
    if not s:
        raise HTTPException(404, "Sharing session not found")
    s.status = "revoked"
    s.revoked_at = datetime.utcnow()
    db.commit()
    return {"revoked": True, "session_public_id": s.public_id, "status": s.status}


def _validate_public_tracking_access(
    token: str,
    request: Optional[Request],
    db: Session,
) -> EmergencyLocationSession:
    client_ip = request.client.host if (request and request.client) else "unknown"
    allowed, retry_after = rate_limiter.is_allowed(
        f"track_{client_ip}", max_requests=TRACK_RATE_LIMIT, window_seconds=60.0
    )
    if not allowed:
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail="Rate limit exceeded for live tracking link. Please wait briefly before retrying.",
            headers={"Retry-After": str(retry_after)},
        )

    if not token or len(token) < 16 or len(token) > 128:
        raise HTTPException(404, "Tracking link is invalid or unavailable")

    session_obj = (
        db.query(EmergencyLocationSession)
        .filter(EmergencyLocationSession.token_hash == _hash_tracking_token(token))
        .first()
    )
    if not session_obj:
        raise HTTPException(404, "Tracking link is invalid or unavailable")

    current_status = _sync_session_expiry(db, session_obj)
    if current_status == "revoked":
        raise HTTPException(403, "This tracking link has been revoked by the user")
    if current_status == "expired":
        raise HTTPException(410, "This emergency tracking link has expired")
    if current_status in ("stopped", "resolved"):
        raise HTTPException(410, "Emergency location sharing has ended")
    return session_obj


@app.get("/track/{token}/data", response_model=PublicTrackOut)
def get_public_tracking_data(
    token: str,
    request: Request,
    db: Session = Depends(get_db),
):
    session_obj = _validate_public_tracking_access(token, request, db)
    owner = db.query(User).filter(User.id == session_obj.owner_id).first()
    first_name = (owner.name.strip().split()[0] if owner and owner.name and owner.name.strip() else "SafeHer User")
    session_obj.access_count = int(session_obj.access_count or 0) + 1
    db.commit()

    stale_seconds = None
    if session_obj.last_location_at:
        stale_seconds = round(max(0.0, (datetime.utcnow() - session_obj.last_location_at).total_seconds()), 1)

    trail_items: List[PublicTrackTrailPoint] = []
    try:
        raw_trail = json.loads(session_obj.recent_trail_json or "[]")
        for item in raw_trail[-15:]:
            ts_str = str(item.get("timestamp", "")).rstrip("Z")
            ts_val = datetime.fromisoformat(ts_str) if ts_str else session_obj.created_at
            trail_items.append(PublicTrackTrailPoint(
                lat=float(item["lat"]),
                lng=float(item["lng"]),
                accuracy_m=item.get("accuracy_m"),
                timestamp=ts_val,
            ))
    except Exception:
        trail_items = []

    return PublicTrackOut(
        status=session_obj.status,
        display_name=first_name,
        reason=session_obj.reason,
        lat=session_obj.last_lat,
        lng=session_obj.last_lng,
        accuracy_m=session_obj.last_accuracy_m,
        speed_mps=round(float(session_obj.last_speed_mps or 0.0), 2),
        last_location_at=session_obj.last_location_at,
        stale_seconds=stale_seconds,
        expires_at=session_obj.expires_at,
        update_interval_seconds=session_obj.update_interval_seconds,
        google_maps_url=build_google_maps_url(session_obj.last_lat, session_obj.last_lng),
        recent_trail=trail_items,
    )


@app.get("/track/{token}", response_class=HTMLResponse)
def view_public_tracking_page(
    token: str,
    request: Request,
    db: Session = Depends(get_db),
):
    sec_headers = {
        "Cache-Control": "no-store, no-cache, must-revalidate",
        "Pragma": "no-cache",
        "Referrer-Policy": "no-referrer",
        "X-Robots-Tag": "noindex, nofollow",
    }
    try:
        session_obj = _validate_public_tracking_access(token, request, db)
    except HTTPException as exc:
        if exc.status_code == 429:
            raise exc
        msg = html.escape(str(exc.detail))
        inactive_html = f"""<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>SafeHer+ Live Tracking Unavailable</title>
<style>body{{font-family:system-ui,-apple-system,sans-serif;background:#0f141c;color:#e2e8f0;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:20px}}
.card{{background:#1a2230;border:1px solid #2d3748;border-radius:16px;padding:24px;max-width:460px;width:100%;text-align:center}}
h1{{color:#ff7b92;font-size:20px;margin:0 0 8px}}p{{color:#94a3b8;font-size:14px;line-height:1.5}}</style>
</head><body><div class="card"><h1>SafeHer+ Tracking Link Inactive</h1><p>{msg}</p></div></body></html>"""
        return HTMLResponse(content=inactive_html, status_code=exc.status_code, headers=sec_headers)

    owner = db.query(User).filter(User.id == session_obj.owner_id).first()
    first_name = html.escape(owner.name.strip().split()[0] if owner and owner.name and owner.name.strip() else "SafeHer User")
    reason_esc = html.escape(session_obj.reason or "emergency_sos")
    token_esc = html.escape(token, quote=True)
    poll_ms = max(4000, min(15000, int(session_obj.update_interval_seconds or 10) * 1000))

    page_html = f"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>SafeHer+ Live Emergency Location</title>
  <link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css" crossorigin="" />
  <style>
    * {{ box-sizing: border-box; }}
    body {{ margin: 0; font-family: system-ui, -apple-system, sans-serif; background: #0f141c; color: #f8fafc; }}
    .wrap {{ max-width: 760px; margin: 0 auto; padding: 16px; display: flex; flex-direction: column; gap: 12px; }}
    .header {{ background: #3b0d1b; border: 1px solid #e6265b; border-radius: 14px; padding: 16px; }}
    .badge {{ display: inline-block; background: #e6265b; color: #fff; font-size: 11px; font-weight: 700; padding: 4px 10px; border-radius: 999px; letter-spacing: 0.4px; }}
    h1 {{ margin: 8px 0 4px; font-size: 20px; }}
    .sub {{ margin: 0; color: #cbd5e1; font-size: 13px; }}
    .card {{ background: #1a2230; border: 1px solid #2b3648; border-radius: 14px; padding: 16px; }}
    .grid {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 10px; }}
    .metric {{ background: #121824; border-radius: 10px; padding: 10px 12px; }}
    .label {{ color: #94a3b8; font-size: 11px; text-transform: uppercase; }}
    .val {{ color: #4ecca3; font-size: 15px; font-weight: 700; margin-top: 3px; word-break: break-word; }}
    #map {{ width: 100%; height: 320px; border-radius: 12px; background: #121824; border: 1px solid #2b3648; }}
    .actions {{ display: flex; flex-wrap: wrap; gap: 10px; }}
    .btn {{ flex: 1; min-width: 180px; text-align: center; text-decoration: none; font-weight: 700; padding: 12px 16px; border-radius: 10px; font-size: 14px; }}
    .btn-primary {{ background: #2563eb; color: #fff; }}
    .btn-secondary {{ background: #263142; color: #e2e8f0; border: 1px solid #3b4960; cursor: pointer; }}
    .note {{ color: #94a3b8; font-size: 12px; line-height: 1.4; }}
  </style>
</head>
<body>
  <div class="wrap">
    <div class="header">
      <span class="badge" id="statusBadge">LIVE EMERGENCY SHARING</span>
      <h1>{first_name} — Emergency Location</h1>
      <p class="sub">Trigger: {reason_esc} · Time-limited private link (expires at <span id="expiresAt">--</span>)</p>
    </div>

    <div class="card">
      <div class="grid">
        <div class="metric"><div class="label">Latest Coordinates</div><div class="val" id="coords">Waiting for GPS fix…</div></div>
        <div class="metric"><div class="label">Last Updated</div><div class="val" id="updatedAt">--</div></div>
        <div class="metric"><div class="label">GPS Accuracy</div><div class="val" id="accuracy">--</div></div>
        <div class="metric"><div class="label">Speed</div><div class="val" id="speed">--</div></div>
      </div>
    </div>

    <div id="map"></div>

    <div class="actions">
      <a class="btn btn-primary" id="gmapsBtn" href="#" target="_blank" rel="noopener noreferrer">Open in Google Maps</a>
      <button class="btn btn-secondary" onclick="refreshTrack()">Refresh Now</button>
    </div>

    <p class="note">SafeHer+ protects privacy: internal user identifiers are never exposed on this page, and access ends automatically upon expiration, resolution, or user revocation.</p>
  </div>

  <script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js" crossorigin=""></script>
  <script>
    const token = "{token_esc}";
    let map = null, marker = null, trailLine = null;
    function ensureMap(lat, lng) {{
      if (typeof L === "undefined") return;
      if (!map) {{
        map = L.map("map").setView([lat, lng], 16);
        L.tileLayer("https://{{s}}.tile.openstreetmap.org/{{z}}/{{x}}/{{y}}.png", {{
          attribution: "&copy; OpenStreetMap contributors"
        }}).addTo(map);
      }}
      if (!marker) {{
        marker = L.marker([lat, lng]).addTo(map);
      }} else {{
        marker.setLatLng([lat, lng]);
      }}
      map.panTo([lat, lng]);
    }}
    async function refreshTrack() {{
      try {{
        const res = await fetch("/track/" + encodeURIComponent(token) + "/data", {{ cache: "no-store" }});
        if (!res.ok) {{
          document.getElementById("statusBadge").textContent = "SESSION ENDED (" + res.status + ")";
          document.getElementById("statusBadge").style.background = "#475569";
          return;
        }}
        const d = await res.json();
        document.getElementById("expiresAt").textContent = new Date(d.expires_at + "Z").toLocaleString();
        if (d.lat !== null && d.lng !== null) {{
          document.getElementById("coords").textContent = d.lat.toFixed(6) + ", " + d.lng.toFixed(6);
          document.getElementById("updatedAt").textContent = d.last_location_at ? new Date(d.last_location_at + "Z").toLocaleTimeString() : "--";
          document.getElementById("accuracy").textContent = d.accuracy_m !== null ? ("±" + Math.round(d.accuracy_m) + " m") : "Standard GPS";
          document.getElementById("speed").textContent = (d.speed_mps || 0).toFixed(1) + " m/s";
          const gbtn = document.getElementById("gmapsBtn");
          gbtn.href = d.google_maps_url || ("https://www.google.com/maps/search/?api=1&query=" + d.lat + "," + d.lng);
          ensureMap(d.lat, d.lng);
          if (map && Array.isArray(d.recent_trail) && d.recent_trail.length > 1) {{
            const pts = d.recent_trail.map(p => [p.lat, p.lng]);
            if (trailLine) trailLine.setLatLngs(pts);
            else trailLine = L.polyline(pts, {{ color: "#e6265b", weight: 4 }}).addTo(map);
          }}
        }} else {{
          document.getElementById("coords").textContent = "Session active — waiting for first GPS fix";
        }}
      }} catch (e) {{
        console.error(e);
      }}
    }}
    refreshTrack();
    setInterval(refreshTrack, {poll_ms});
  </script>
</body>
</html>"""
    return HTMLResponse(content=page_html, headers=sec_headers)


# ---- location + behavioral profile ----
@app.post("/location/ping")
def ping_location(payload: LocationIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    if not _is_valid_coordinate_pair(payload.lat, payload.lng):
        raise HTTPException(422, "Invalid location coordinates")
    session_obj = None
    if payload.sharing_session_id:
        session_obj = (
            db.query(EmergencyLocationSession)
            .filter(
                EmergencyLocationSession.owner_id == user.id,
                EmergencyLocationSession.public_id == payload.sharing_session_id,
            )
            .first()
        )
    loc = LocationPing(
        client_id=payload.client_id,
        lat=payload.lat,
        lng=payload.lng,
        accuracy_m=payload.accuracy_m,
        speed_mps=payload.speed_mps,
        was_offline=payload.was_offline,
        timestamp=payload.timestamp or datetime.utcnow(),
        journey_client_id=payload.journey_client_id,
        sharing_session_id=session_obj.id if session_obj else None,
        owner_id=user.id,
    )
    db.add(loc); db.commit()
    if session_obj and _sync_session_expiry(db, session_obj) == "active":
        _apply_location_to_session(session_obj, payload.lat, payload.lng, payload.accuracy_m, payload.speed_mps, loc.timestamp)
        db.commit()
    _update_behavioral_profile(db, user, payload.lat, payload.lng)
    return {
        "received": True,
        "timestamp": loc.timestamp,
        "was_offline": loc.was_offline,
        "accuracy_m": loc.accuracy_m,
        "google_maps_url": build_google_maps_url(loc.lat, loc.lng),
    }

@app.get("/location/history", response_model=List[LocationIn])
def location_history(user: User = Depends(get_current_user), db: Session = Depends(get_db), limit: int = 50):
    locs = db.query(LocationPing).filter(LocationPing.owner_id == user.id).order_by(LocationPing.timestamp.desc()).limit(limit).all()
    return [
        LocationIn(
            client_id=loc.client_id,
            lat=loc.lat,
            lng=loc.lng,
            accuracy_m=loc.accuracy_m,
            speed_mps=loc.speed_mps,
            was_offline=loc.was_offline,
            timestamp=loc.timestamp,
            journey_client_id=loc.journey_client_id
        )
        for loc in locs
    ]

def _update_behavioral_profile(db: Session, user: User, lat: float, lng: float):
    """Very simple online clustering: fold this ping into an existing frequent
    place if within 150m, otherwise create a new candidate place."""
    hour = datetime.utcnow().hour
    places = db.query(FrequentPlace).filter(FrequentPlace.owner_id == user.id).all()
    for p in places:
        if haversine_m(lat, lng, p.lat, p.lng) <= 150:
            p.visit_count += 1
            p.typical_hour_start = min(p.typical_hour_start, hour)
            p.typical_hour_end = max(p.typical_hour_end, hour)
            db.commit()
            return
    db.add(FrequentPlace(lat=lat, lng=lng, owner_id=user.id,
                          typical_hour_start=hour, typical_hour_end=hour,
                          label=f"Place near {lat:.3f},{lng:.3f}"))
    db.commit()

@app.get("/profile/places")
def profile_places(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    return db.query(FrequentPlace).filter(FrequentPlace.owner_id == user.id).order_by(FrequentPlace.visit_count.desc()).all()

def _latest_location_payload(db: Session, owner: User, minutes_ahead: float) -> dict:
    loc = db.query(LocationPing).filter(LocationPing.owner_id == owner.id).order_by(LocationPing.timestamp.desc()).first()
    if not loc:
        return None
    now = datetime.utcnow()
    stale = max(0.0, (now - loc.timestamp).total_seconds())
    is_online = stale <= 300  # pings normally arrive every 3-30s; 5 min gap = gone quiet
    prev = (db.query(LocationPing).filter(LocationPing.owner_id == owner.id,
                                          LocationPing.timestamp < loc.timestamp)
            .order_by(LocationPing.timestamp.desc()).first())
    speed = float(loc.speed_mps or (prev.speed_mps if prev else 0.0) or 0.0)

    estimated = None
    is_estimated = False
    if not is_online and minutes_ahead > 0 and speed > 0.0:
        # The phone has gone quiet (powered off / lost signal). Extrapolate the
        # most likely position from the last heading+speed, with confidence that
        # decays the longer the silence lasts.
        bearing = bearing_deg(prev.lat, prev.lng, loc.lat, loc.lng) if prev else 0.0
        ahead_seconds = 60.0 * mins_or_zero(minutes_ahead)
        est_lat, est_lng = destination_point_m(loc.lat, loc.lng, bearing, speed * ahead_seconds)
        confidence = max(0.0, 1.0 - stale / 3600.0)   # full confidence now, ~zero after 1h
        is_estimated = True
        estimated = {
            "lat": est_lat, "lng": est_lng,
            "minutes_ahead": round(minutes_ahead, 1),
            "bearing_deg": round(bearing, 1),
            "speed_mps": round(speed, 2),
            "confidence": round(confidence, 3),
            "extrapolated_until": (loc.timestamp + timedelta(minutes=minutes_ahead)).isoformat() + "Z",
        }

    return {
        "lat": loc.lat, "lng": loc.lng,
        "speed_mps": round(speed, 2),
        "timestamp": loc.timestamp,
        "stale_seconds": round(stale, 1),
        "is_online": is_online,
        "last_was_offline": bool(loc.was_offline),
        "is_estimated": is_estimated,
        "estimated": estimated,
    }


def mins_or_zero(v: float) -> float:
    try:
        return max(0.0, float(v))
    except (TypeError, ValueError):
        return 0.0


@app.get("/location/latest", response_model=LatestLocationOut)
def latest_location(user: User = Depends(get_current_user), db: Session = Depends(get_db),
                    minutes_ahead: float = 5.0):
    payload = _latest_location_payload(db, user, minutes_ahead)
    if payload is None:
        raise HTTPException(404, "No location recorded yet")
    return payload

@app.get("/guardians", response_model=List[GuardianOut])
def list_guardians(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    return db.query(GuardianTrust).filter(GuardianTrust.owner_id == user.id).all()

@app.post("/guardians", response_model=GuardianOut)
def add_guardian(payload: GuardianIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    email = payload.guardian_email.strip().lower()
    if not email or "@" not in email:
        raise HTTPException(400, "Provide a valid guardian email")
    dup = db.query(GuardianTrust).filter(GuardianTrust.owner_id == user.id,
                                         func.lower(GuardianTrust.guardian_email) == email).first()
    if dup:
        raise HTTPException(400, "That guardian is already trusted")
    g = GuardianTrust(owner_id=user.id, guardian_email=email)
    db.add(g); db.commit(); db.refresh(g)
    return g

@app.delete("/guardians/{guardian_id}")
def remove_guardian(guardian_id: int, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    g = db.query(GuardianTrust).filter(GuardianTrust.id == guardian_id, GuardianTrust.owner_id == user.id).first()
    if not g:
        raise HTTPException(404, "Guardian not found")
    db.delete(g); db.commit()
    return {"deleted": guardian_id}

@app.get("/users/{user_id}/location/latest", response_model=GuardianTrackOut)
def guardian_latest_location(user_id: int, minutes_ahead: float = 5.0,
                             user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    """Live-tracking for a trusted guardian: the tracked user's own account
    is consulted if the caller IS that user; otherwise the caller must have
    been added to that user's GuardianTrust list (by email). Works even after
    the phone is switched off / has no network — the response includes the
    last fix as well as a short predicted path (see EstimatedFix)."""
    owner = db.query(User).filter(User.id == user_id).first()
    if not owner:
        raise HTTPException(404, "User not found")
    if user.id != owner.id:
        trusted = (db.query(GuardianTrust)
                   .filter(GuardianTrust.owner_id == user_id,
                           func.lower(GuardianTrust.guardian_email) == user.email.lower())
                   .first())
        if not trusted:
            raise HTTPException(403, "You are not a trusted guardian of this user")
    payload = _latest_location_payload(db, owner, minutes_ahead)
    if payload is None:
        raise HTTPException(404, "No location recorded yet for this user")
    return {"user_id": user_id, "user_name": owner.name, "tracked_by": user.email, **payload}

@app.post("/devices/token", response_model=DeviceTokenOut)
@app.post("/api/notifications/device-token", response_model=DeviceTokenOut)
@app.post("/notifications/device-token", response_model=DeviceTokenOut)
def register_device_token(payload: DeviceTokenIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    existing = (db.query(DeviceToken)
                .filter(DeviceToken.user_id == user.id, DeviceToken.token == payload.token)
                .first())
    if not existing:
        existing = DeviceToken(user_id=user.id, token=payload.token, platform=payload.platform)
        db.add(existing)
    else:
        existing.platform = payload.platform
    existing.updated_at = datetime.utcnow()
    db.commit()
    db.refresh(existing)
    return existing

@app.delete("/api/notifications/device-token")
@app.delete("/notifications/device-token")
def unregister_device_token(payload: DeviceTokenIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    existing = (db.query(DeviceToken)
                .filter(DeviceToken.user_id == user.id, DeviceToken.token == payload.token)
                .first())
    if existing:
        db.delete(existing)
        db.commit()
        return {"deleted": True, "token": payload.token}
    return {"deleted": False, "message": "Token not registered"}

@app.get("/api/notifications/device-tokens", response_model=List[DeviceTokenOut])
@app.get("/notifications/device-tokens", response_model=List[DeviceTokenOut])
def list_device_tokens(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    return db.query(DeviceToken).filter(DeviceToken.user_id == user.id).all()

# ---- risk assessment (core engine) ----
@app.post("/risk/assess", response_model=RiskAssessmentOut)
def risk_assess(ctx: RiskContextIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    res = assess_risk(db, user, ctx)
    if res.risk_level in ["HIGH_RISK", "CRITICAL"]:
        res_dict = res.dict() if hasattr(res, "dict") else res.model_dump()
        NotificationService.send_risk_elevation_alert(db, user, res_dict, ctx.lat, ctx.lng)
    return res

# ---- voice distress detection & privacy-respecting settings ----
@app.get("/voice/settings", response_model=VoiceSettingsOut)
@app.get("/users/me/voice-settings", response_model=VoiceSettingsOut)
def get_voice_settings(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    setting = db.query(UserVoiceSetting).filter(UserVoiceSetting.user_id == user.id).first()
    if not setting:
        setting = UserVoiceSetting(user_id=user.id, enabled=False, sensitivity="MEDIUM",
                                   default_action="CONFIRMATION_COUNTDOWN", custom_keywords_json="[]",
                                   cooldown_seconds=12.0)
        db.add(setting); db.commit(); db.refresh(setting)
    custom_kws = json.loads(setting.custom_keywords_json or "[]")
    default_cfg = VoiceDetectionConfig()
    return VoiceSettingsOut(
        enabled=setting.enabled,
        sensitivity=setting.sensitivity,
        default_action=setting.default_action,
        custom_keywords=custom_kws,
        cooldown_seconds=setting.cooldown_seconds,
        supported_keywords=default_cfg.supported_keywords
    )

@app.put("/voice/settings", response_model=VoiceSettingsOut)
@app.put("/users/me/voice-settings", response_model=VoiceSettingsOut)
def update_voice_settings(payload: VoiceSettingsIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    setting = db.query(UserVoiceSetting).filter(UserVoiceSetting.user_id == user.id).first()
    if not setting:
        setting = UserVoiceSetting(user_id=user.id)
        db.add(setting)
    setting.enabled = payload.enabled
    setting.sensitivity = payload.sensitivity.upper() if payload.sensitivity.upper() in ["LOW", "MEDIUM", "HIGH"] else "MEDIUM"
    setting.default_action = payload.default_action if payload.default_action in ["LOCAL_ALARM", "CONFIRMATION_COUNTDOWN", "AUTO_SOS"] else "CONFIRMATION_COUNTDOWN"
    setting.custom_keywords_json = json.dumps(payload.custom_keywords or [])
    setting.cooldown_seconds = max(5.0, min(60.0, float(payload.cooldown_seconds)))
    setting.updated_at = datetime.utcnow()
    db.commit(); db.refresh(setting)
    default_cfg = VoiceDetectionConfig()
    return VoiceSettingsOut(
        enabled=setting.enabled,
        sensitivity=setting.sensitivity,
        default_action=setting.default_action,
        custom_keywords=payload.custom_keywords or [],
        cooldown_seconds=setting.cooldown_seconds,
        supported_keywords=default_cfg.supported_keywords
    )

_VOICE_DETECTOR_CACHE: Dict[int, AudioDistressDetector] = {}

@app.post("/voice/assess", response_model=VoiceAssessmentOut)
def assess_voice_distress(payload: VoiceAssessmentIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    """
    Evaluates transcribed voice or extracted acoustic features with contextual risk fusion.
    Privacy Guarantee: Never stores or persists raw audio. All processing is strictly ephemeral.
    """
    setting = db.query(UserVoiceSetting).filter(UserVoiceSetting.user_id == user.id).first()
    if not setting:
        setting = UserVoiceSetting(user_id=user.id, enabled=False)
        db.add(setting); db.commit(); db.refresh(setting)

    custom_kws = json.loads(setting.custom_keywords_json or "[]")
    detector = _VOICE_DETECTOR_CACHE.get(user.id)
    if detector is None:
        cfg = VoiceDetectionConfig(
            enabled=setting.enabled,
            sensitivity=setting.sensitivity,
            default_action=setting.default_action,
            cooldown_seconds=setting.cooldown_seconds,
            custom_keywords=custom_kws
        )
        detector = AudioDistressDetector(config=cfg)
        _VOICE_DETECTOR_CACHE[user.id] = detector
    else:
        detector.config.enabled = setting.enabled
        detector.config.sensitivity = setting.sensitivity
        detector.config.default_action = setting.default_action
        detector.config.cooldown_seconds = setting.cooldown_seconds
        detector.config.custom_keywords = custom_kws

    # Compute or estimate ambient risk context
    ambient_risk = payload.contextual_risk_score
    if ambient_risk is None:
        if payload.lat is not None and payload.lng is not None:
            ctx = RiskContextIn(lat=payload.lat, lng=payload.lng)
            assess_res = assess_risk(db, user, ctx)
            ambient_risk = assess_res.risk_score
        else:
            ambient_risk = 0.15

    acoustic_features = None
    if payload.rms_db is not None or payload.spectral_centroid_hz is not None:
        acoustic_features = AcousticFeatures(
            rms_db=payload.rms_db if payload.rms_db is not None else -45.0,
            zero_crossing_rate=payload.zero_crossing_rate if payload.zero_crossing_rate is not None else 0.05,
            spectral_centroid_hz=payload.spectral_centroid_hz if payload.spectral_centroid_hz is not None else 1200.0,
            pitch_hz=220.0,
            duration_seconds=1.0
        )

    res = detector.evaluate_distress(
        transcript=payload.transcript,
        acoustic_features=acoustic_features,
        contextual_risk_score=ambient_risk
    )

    # Log incident only on confirmed distress trigger
    if res.distress_detected and res.recommended_action in ["AUTO_SOS", "CONFIRMATION_COUNTDOWN"]:
        db.add(Incident(
            owner_id=user.id,
            kind="voice_distress",
            risk_level="CRITICAL" if res.recommended_action == "AUTO_SOS" else "HIGH_RISK",
            risk_score=res.joint_fused_risk,
            factors_json=json.dumps({
                "matched_phrase": res.matched_phrase,
                "distress_confidence": res.distress_confidence,
                "recommended_action": res.recommended_action,
                "lexical_confidence": res.lexical_confidence,
                "acoustic_stress": res.acoustic_stress_score
            }),
            lat=payload.lat,
            lng=payload.lng
        ))
        db.commit()

    return VoiceAssessmentOut(
        distress_detected=res.distress_detected,
        distress_confidence=res.distress_confidence,
        matched_phrase=res.matched_phrase,
        acoustic_stress_score=res.acoustic_stress_score,
        lexical_confidence=res.lexical_confidence,
        joint_fused_risk=res.joint_fused_risk,
        recommended_action=res.recommended_action,
        explanation=res.explanation,
        is_in_cooldown=res.is_in_cooldown
    )

# ---- risk zones ----
@app.get("/riskzones", response_model=List[RiskZoneOut])
def list_risk_zones(db: Session = Depends(get_db)):
    return db.query(RiskZone).all()

@app.post("/riskzones", response_model=RiskZoneOut)
def add_risk_zone(zone: RiskZoneIn, admin: User = Depends(get_current_admin_user), db: Session = Depends(get_db)):
    z = RiskZone(lat=zone.lat, lng=zone.lng, radius_m=zone.radius_m, risk_score=zone.risk_score, label=zone.label)
    db.add(z); db.commit(); db.refresh(z)
    return z

# ---- journeys ----
@app.post("/journey/start", response_model=JourneyOut)
def start_journey(payload: JourneyStart, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    if payload.client_id:
        existing = db.query(Journey).filter(Journey.owner_id == user.id, Journey.client_id == payload.client_id).first()
        if existing:
            return existing
    j = Journey(owner_id=user.id, client_id=payload.client_id,
                origin_lat=payload.origin_lat, origin_lng=payload.origin_lng,
                dest_lat=payload.dest_lat, dest_lng=payload.dest_lng,
                max_deviation_m=payload.max_deviation_m,
                last_lat=payload.origin_lat, last_lng=payload.origin_lng)
    db.add(j); db.commit(); db.refresh(j)
    return j

@app.post("/journey/ping", response_model=JourneyOut)
def ping_journey(payload: JourneyPing, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    j = db.query(Journey).filter(Journey.id == payload.journey_id, Journey.owner_id == user.id).first()
    if not j: raise HTTPException(404, "Journey not found")
    j.last_lat, j.last_lng, j.last_ping_at = payload.lat, payload.lng, datetime.utcnow()
    if haversine_m(payload.lat, payload.lng, j.dest_lat, j.dest_lng) < 60:
        j.status = "completed"
    db.commit(); db.refresh(j)
    return j

@app.post("/journey/{journey_id}/end", response_model=JourneyOut)
def end_journey(journey_id: int, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    j = db.query(Journey).filter(Journey.id == journey_id, Journey.owner_id == user.id).first()
    if not j: raise HTTPException(404, "Journey not found")
    j.status = "cancelled"
    db.commit(); db.refresh(j)
    return j

@app.get("/journeys", response_model=List[JourneyOut])
def list_journeys(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    return db.query(Journey).filter(Journey.owner_id == user.id).order_by(Journey.started_at.desc()).all()

@app.get("/journey/active", response_model=Optional[JourneyOut])
def get_active_journey(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    return db.query(Journey).filter(Journey.owner_id == user.id, Journey.status == "active").order_by(Journey.started_at.desc()).first()

# ---- SOS with countdown / cancel (false-alarm reduction) ----
@app.post("/sos/arm", response_model=SOSOut)
def arm_sos(payload: SOSIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    if payload.client_id:
        existing = db.query(SOSAlert).filter(SOSAlert.owner_id == user.id, SOSAlert.client_id == payload.client_id).first()
        if existing:
            return existing
    alert = SOSAlert(client_id=payload.client_id, lat=payload.lat, lng=payload.lng, reason=payload.reason, risk_score=payload.risk_score,
                      status="armed", escalate_at=datetime.utcnow() + timedelta(seconds=SOS_COUNTDOWN_SECONDS),
                      delivered_via=payload.delivered_via, owner_id=user.id)
    db.add(alert); db.commit(); db.refresh(alert)
    return alert

@app.post("/sos/cancel")
def cancel_sos(payload: SOSCancel, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    alert = db.query(SOSAlert).filter(SOSAlert.id == payload.alert_id, SOSAlert.owner_id == user.id).first()
    if not alert: raise HTTPException(404, "Alert not found")
    alert.status = "cancelled"
    _stop_user_sharing_sessions(db, user.id, resolution_status="resolved", sos_alert_id=alert.id)
    db.commit()
    return {"cancelled": payload.alert_id}


@app.post("/sos/{alert_id}/resolve")
def resolve_sos(alert_id: int, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    """Resolves an SOS alert and automatically terminates its active live location sharing session."""
    alert = db.query(SOSAlert).filter(SOSAlert.id == alert_id, SOSAlert.owner_id == user.id).first()
    if not alert:
        raise HTTPException(404, "Alert not found")
    alert.status = "resolved"
    stopped_count = _stop_user_sharing_sessions(db, user.id, resolution_status="resolved", sos_alert_id=alert.id)
    db.commit()
    return {"resolved": alert_id, "stopped_sharing_sessions": stopped_count}

def _prepared_contacts_for_user(db: Session, user_id: int) -> List[SOSPreparedContactOut]:
    rows = (
        db.query(Contact)
        .filter(Contact.owner_id == user_id, Contact.is_selected == True)
        .order_by(Contact.priority.asc(), Contact.id.asc())
        .all()
    )
    out = []
    for c in rows:
        e164 = c.phone_normalized or f"{c.country_code or '+91'}{c.phone}"
        out.append(SOSPreparedContactOut(
            id=c.id,
            name=c.name,
            phone_normalized=e164,
            relationship=c.relationship or "Family",
            priority=int(c.priority or 1),
            status="REQUIRES_USER_ACTION",
        ))
    return out


def _classify_fcm_dispatch(res: Optional[Dict[str, Any]]) -> Tuple[str, bool, Optional[str]]:
    if not isinstance(res, dict):
        return "failed", False, "Push notification service returned no response"
    st = str(res.get("status") or "")
    ok_cnt = int(res.get("success_count") or 0)
    if st in ("sent", "partial_failure") and ok_cnt > 0:
        return "fcm_accepted", True, None
    if st == "simulated_success":
        return "simulated_mock_unverified", False, "Push gateway in simulated mock mode; real device delivery unverified"
    if st == "no_devices_registered":
        return "no_devices_registered", False, "No guardian device push tokens registered"
    return "failed", False, str(res.get("error") or f"Push dispatch failed ({st})")


def _dispatch_sos_network_notification(
    db: Session,
    user: User,
    alert: SOSAlert,
    tracking_url: Optional[str] = None,
    google_maps_url: Optional[str] = None,
) -> Dict[str, Any]:
    res = NotificationService.send_emergency_sos_broadcast(
        db,
        user,
        alert,
        tracking_url=tracking_url,
        google_maps_url=google_maps_url,
    )
    net_status, verified, err_msg = _classify_fcm_dispatch(res)
    alert.network_delivery_status = net_status
    alert.network_delivery_verified = verified
    alert.network_dispatch_attempts = int(alert.network_dispatch_attempts or 0) + 1
    alert.last_dispatch_attempt_at = datetime.utcnow()
    alert.dispatch_error = err_msg
    db.commit()
    db.refresh(alert)
    return res


@app.post("/sos", response_model=SOSOut)
def raise_sos(payload: SOSIn, request: Request = None, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    """Immediate confirmed SOS (countdown already elapsed client-side, or a
    critical event that skips the grace period entirely)."""
    # Rate limit emergency SOS dispatches to prevent flooding / DoS attacks
    allowed, retry_after = rate_limiter.is_allowed(f"sos_{user.id}", max_requests=SOS_RATE_LIMIT, window_seconds=60.0)
    if not allowed:
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail=f"Too many SOS requests received in a short interval. Please wait {retry_after} seconds.",
            headers={"Retry-After": str(retry_after)}
        )

    prepared_contacts = _prepared_contacts_for_user(db, user.id)

    if payload.client_id:
        existing = db.query(SOSAlert).filter(SOSAlert.owner_id == user.id, SOSAlert.client_id == payload.client_id).first()
        if existing:
            gmaps = build_google_maps_url(existing.lat, existing.lng)
            sess = (
                db.query(EmergencyLocationSession)
                .filter(EmergencyLocationSession.sos_alert_id == existing.id, EmergencyLocationSession.owner_id == user.id)
                .order_by(EmergencyLocationSession.created_at.desc())
                .first()
            )
            return SOSOut(
                id=existing.id, client_id=existing.client_id, lat=existing.lat, lng=existing.lng,
                reason=existing.reason, risk_score=existing.risk_score, status=existing.status,
                delivered_via=existing.delivered_via, timestamp=existing.timestamp,
                tracking_session_id=sess.public_id if sess else None,
                tracking_expires_at=sess.expires_at if sess else None,
                google_maps_url=gmaps,
                network_delivery_status=existing.network_delivery_status or "pending",
                network_delivery_verified=bool(existing.network_delivery_verified),
                network_dispatch_attempts=int(existing.network_dispatch_attempts or 0),
                prepared_contacts=prepared_contacts,
            )

    alert = SOSAlert(client_id=payload.client_id, lat=payload.lat, lng=payload.lng, reason=payload.reason,
                     risk_score=payload.risk_score, status="confirmed", delivered_via=payload.delivered_via,
                     owner_id=user.id)
    active_j = None
    jid = payload.journey_id
    jclient_id = payload.journey_client_id
    if jid is None:
        active_j = db.query(Journey).filter(Journey.owner_id == user.id, Journey.status == "active").order_by(Journey.started_at.desc()).first()
        if active_j:
            jid = active_j.id
            jclient_id = active_j.client_id

    db.add(alert); db.commit(); db.refresh(alert)
    sos_factors = {"reason": payload.reason, "delivered_via": payload.delivered_via, "client_id": payload.client_id}
    if payload.device_metadata:
        sos_factors["device_metadata"] = payload.device_metadata
    db.add(Incident(owner_id=user.id, kind="sos", risk_level="CRITICAL", risk_score=payload.risk_score,
                     factors_json=json.dumps(sos_factors),
                     lat=payload.lat, lng=payload.lng,
                     is_confirmed_incident=True,
                     journey_id=jid,
                     journey_client_id=jclient_id))
    db.commit()

    # Automatically provision a secure, time-limited live tracking session if enabled
    tracking_session_id = None
    tracking_url = None
    tracking_expires_at = None
    gmaps_url = build_google_maps_url(payload.lat, payload.lng)
    contact_settings = _get_or_create_contact_settings(db, user)
    if contact_settings.location_sharing_enabled and contact_settings.include_live_tracking_link:
        session_obj, raw_token = _create_sharing_session(
            db=db,
            user=user,
            sos_alert_id=alert.id,
            duration_minutes=60,
            update_interval_seconds=10,
            reason=payload.reason,
            lat=payload.lat,
            lng=payload.lng,
        )
        base = _resolve_public_base_url(request)
        tracking_session_id = session_obj.public_id
        tracking_url = f"{base}/track/{raw_token}" if base else f"/track/{raw_token}"
        tracking_expires_at = session_obj.expires_at

    # Fan out emergency alerts to registered device tokens & record honest delivery status
    _dispatch_sos_network_notification(
        db=db,
        user=user,
        alert=alert,
        tracking_url=tracking_url,
        google_maps_url=gmaps_url,
    )
    return SOSOut(
        id=alert.id,
        client_id=alert.client_id,
        lat=alert.lat,
        lng=alert.lng,
        reason=alert.reason,
        risk_score=alert.risk_score,
        status=alert.status,
        delivered_via=alert.delivered_via,
        timestamp=alert.timestamp,
        tracking_session_id=tracking_session_id,
        tracking_url=tracking_url,
        tracking_expires_at=tracking_expires_at,
        google_maps_url=gmaps_url,
        network_delivery_status=alert.network_delivery_status or "pending",
        network_delivery_verified=bool(alert.network_delivery_verified),
        network_dispatch_attempts=int(alert.network_dispatch_attempts or 0),
        prepared_contacts=prepared_contacts,
    )


@app.get("/sos/{alert_id}/delivery-status", response_model=SOSDeliveryStatusOut)
def get_sos_delivery_status(alert_id: int, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    alert = db.query(SOSAlert).filter(SOSAlert.id == alert_id, SOSAlert.owner_id == user.id).first()
    if not alert:
        raise HTTPException(404, "Alert not found")
    return SOSDeliveryStatusOut(
        alert_id=alert.id,
        client_id=alert.client_id,
        network_delivery_status=alert.network_delivery_status or "pending",
        network_delivery_verified=bool(alert.network_delivery_verified),
        network_dispatch_attempts=int(alert.network_dispatch_attempts or 0),
        dispatch_error=alert.dispatch_error,
        last_dispatch_attempt_at=alert.last_dispatch_attempt_at,
        prepared_contacts=_prepared_contacts_for_user(db, user.id),
    )


@app.post("/sos/{alert_id}/retry-notification", response_model=SOSRetryOut)
def retry_sos_notification(alert_id: int, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    """Safely retries failed or unverified network push notifications without creating duplicate SOS alerts."""
    alert = db.query(SOSAlert).filter(SOSAlert.id == alert_id, SOSAlert.owner_id == user.id).first()
    if not alert:
        raise HTTPException(404, "Alert not found")
    if alert.network_delivery_verified and alert.network_delivery_status == "fcm_accepted":
        return SOSRetryOut(
            alert_id=alert.id,
            retried=False,
            already_dispatched=True,
            network_delivery_status=alert.network_delivery_status,
            network_delivery_verified=True,
            network_dispatch_attempts=int(alert.network_dispatch_attempts or 0),
            detail="Notification already accepted by FCM gateway; duplicate dispatch skipped.",
        )

    gmaps = build_google_maps_url(alert.lat, alert.lng)
    _dispatch_sos_network_notification(db=db, user=user, alert=alert, google_maps_url=gmaps)
    return SOSRetryOut(
        alert_id=alert.id,
        retried=True,
        already_dispatched=False,
        network_delivery_status=alert.network_delivery_status or "pending",
        network_delivery_verified=bool(alert.network_delivery_verified),
        network_dispatch_attempts=int(alert.network_dispatch_attempts or 0),
        detail=alert.dispatch_error or "Notification retry completed.",
    )

@app.get("/sos/history", response_model=List[SOSOut])
def sos_history(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    return db.query(SOSAlert).filter(SOSAlert.owner_id == user.id).order_by(SOSAlert.timestamp.desc()).all()

# ---- incident / alert history ----
@app.get("/incidents", response_model=List[IncidentOut])
def list_incidents(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    return db.query(Incident).filter(Incident.owner_id == user.id).order_by(Incident.timestamp.desc()).limit(50).all()

# ---- offline sync ----
@app.post("/sync/batch")
def sync_batch(payload: SyncBatchIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    """Called once connectivity returns after an offline period: uploads
    every queued location ping and SOS event the device recorded locally."""
    loc_count = 0
    sos_count = 0
    for loc in payload.locations:
        if not _is_valid_coordinate_pair(loc.lat, loc.lng):
            continue
        if loc.client_id:
            dup = db.query(LocationPing).filter(LocationPing.owner_id == user.id, LocationPing.client_id == loc.client_id).first()
            if dup:
                continue
        session_obj = None
        if loc.sharing_session_id:
            session_obj = (
                db.query(EmergencyLocationSession)
                .filter(
                    EmergencyLocationSession.owner_id == user.id,
                    EmergencyLocationSession.public_id == loc.sharing_session_id,
                )
                .first()
            )
        ping_ts = loc.timestamp or datetime.utcnow()
        db.add(LocationPing(
            client_id=loc.client_id, lat=loc.lat, lng=loc.lng,
            accuracy_m=loc.accuracy_m, speed_mps=loc.speed_mps,
            was_offline=True, journey_client_id=loc.journey_client_id,
            sharing_session_id=session_obj.id if session_obj else None,
            timestamp=ping_ts, owner_id=user.id,
        ))
        if session_obj and _sync_session_expiry(db, session_obj) == "active":
            _apply_location_to_session(session_obj, loc.lat, loc.lng, loc.accuracy_m, loc.speed_mps, ping_ts)
        loc_count += 1

    for s in payload.sos_events:
        if s.client_id:
            dup = db.query(SOSAlert).filter(SOSAlert.owner_id == user.id, SOSAlert.client_id == s.client_id).first()
            if dup:
                continue
        alert = SOSAlert(client_id=s.client_id, lat=s.lat, lng=s.lng, reason=s.reason, risk_score=s.risk_score,
                         status="confirmed", delivered_via="queued_offline", owner_id=user.id)
        db.add(alert)
        sos_count += 1
    db.commit()
    return {"synced_locations": loc_count, "synced_sos": sos_count}

@app.post("/sync/comprehensive")
def sync_comprehensive(payload: ComprehensiveSyncIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    """Comprehensive offline sync supporting client UUID idempotency across
    journeys, breadcrumb locations, risk events, assessments, and SOS alerts."""
    synced_journeys = 0
    synced_locations = 0
    synced_risk_events = 0
    synced_assessments = 0
    synced_emergency_alerts = 0
    synced_behavior = 0

    # 1. Sync Journeys
    for j in payload.journeys:
        existing = db.query(Journey).filter(Journey.owner_id == user.id, Journey.client_id == j.client_id).first()
        if existing:
            existing.status = j.status
            existing.last_lat = j.last_lat or existing.last_lat
            existing.last_lng = j.last_lng or existing.last_lng
        else:
            new_j = Journey(
                owner_id=user.id,
                client_id=j.client_id,
                origin_lat=j.origin_lat,
                origin_lng=j.origin_lng,
                dest_lat=j.dest_lat,
                dest_lng=j.dest_lng,
                status=j.status,
                max_deviation_m=j.max_deviation_m,
                started_at=j.started_at or datetime.utcnow(),
                last_lat=j.last_lat or j.origin_lat,
                last_lng=j.last_lng or j.origin_lng,
                last_ping_at=j.last_ping_at or datetime.utcnow()
            )
            db.add(new_j)
            synced_journeys += 1

    # 2. Sync Locations
    for loc in payload.locations:
        if loc.client_id:
            dup = db.query(LocationPing).filter(LocationPing.owner_id == user.id, LocationPing.client_id == loc.client_id).first()
            if dup:
                continue
        db.add(LocationPing(
            client_id=loc.client_id,
            journey_client_id=loc.journey_client_id,
            lat=loc.lat,
            lng=loc.lng,
            speed_mps=loc.speed_mps,
            was_offline=True,
            timestamp=loc.timestamp or datetime.utcnow(),
            owner_id=user.id
        ))
        synced_locations += 1

    # 3. Sync Risk Events (Route deviations, etc.)
    for re in payload.risk_events:
        if re.client_id:
            dup = db.query(Incident).filter(Incident.owner_id == user.id, Incident.client_id == re.client_id).first()
            if dup:
                continue
        db.add(Incident(
            client_id=re.client_id,
            owner_id=user.id,
            kind=f"journey_risk_{re.event_type}",
            risk_level=re.risk_level,
            risk_score=re.risk_score,
            factors_json=json.dumps({"journey_client_id": re.journey_client_id, "event_type": re.event_type}),
            lat=re.lat,
            lng=re.lng,
            timestamp=re.timestamp or datetime.utcnow(),
            is_confirmed_incident=False,
            journey_client_id=re.journey_client_id
        ))
        synced_risk_events += 1

    # 4. Sync Risk Assessments
    for ra in payload.risk_assessments:
        if ra.client_id:
            dup = db.query(Incident).filter(Incident.owner_id == user.id, Incident.client_id == ra.client_id).first()
            if dup:
                continue
        db.add(Incident(
            client_id=ra.client_id,
            owner_id=user.id,
            kind="offline_risk_assessment",
            risk_level=ra.risk_level,
            risk_score=ra.risk_score,
            factors_json=ra.factors_json or "{}",
            lat=ra.lat,
            lng=ra.lng,
            timestamp=ra.timestamp or datetime.utcnow(),
            is_confirmed_incident=False,
            journey_id=ra.journey_id,
            journey_client_id=ra.journey_client_id
        ))
        synced_assessments += 1

    # 5. Sync Emergency Alerts
    for alert_in in payload.emergency_alerts:
        existing = db.query(SOSAlert).filter(SOSAlert.owner_id == user.id, SOSAlert.client_id == alert_in.client_id).first()
        if not existing:
            new_alert = SOSAlert(
                client_id=alert_in.client_id,
                lat=alert_in.lat,
                lng=alert_in.lng,
                reason=alert_in.trigger_type,
                risk_score=alert_in.risk_score,
                status="confirmed",
                delivered_via="queued_offline",
                timestamp=alert_in.timestamp or datetime.utcnow(),
                owner_id=user.id
            )
            db.add(new_alert)
            db.add(Incident(
                client_id=f"incident_{alert_in.client_id}",
                owner_id=user.id,
                kind="offline_sos",
                risk_level="CRITICAL",
                risk_score=alert_in.risk_score,
                factors_json=json.dumps({"trigger_type": alert_in.trigger_type, "delivered_via": "queued_offline"}),
                lat=alert_in.lat,
                lng=alert_in.lng,
                timestamp=alert_in.timestamp or datetime.utcnow(),
                is_confirmed_incident=True
            ))
            synced_emergency_alerts += 1
            # Broadcast synced emergency alert
            NotificationService.send_emergency_sos_broadcast(db, user, new_alert)

    # 6. Sync Behavior Observations
    for obs in payload.behavior_observations:
        if obs.dwell_minutes >= 10.0 and not obs.is_anomaly:
            # Check if near an existing frequent place (< 200m)
            matched = False
            for fp in db.query(FrequentPlace).filter(FrequentPlace.owner_id == user.id).all():
                if haversine_m(obs.lat, obs.lng, fp.lat, fp.lng) < 200:
                    fp.visit_count += 1
                    matched = True
                    break
            if not matched:
                db.add(FrequentPlace(
                    lat=obs.lat,
                    lng=obs.lng,
                    label="Learned offline place",
                    visit_count=1,
                    typical_hour_start=max(0, obs.hour_of_day - 1),
                    typical_hour_end=min(23, obs.hour_of_day + 1),
                    owner_id=user.id
                ))
            synced_behavior += 1

    db.commit()
    return {
        "synced_journeys": synced_journeys,
        "synced_locations": synced_locations,
        "synced_risk_events": synced_risk_events,
        "synced_assessments": synced_assessments,
        "synced_emergency_alerts": synced_emergency_alerts,
        "synced_behavior": synced_behavior
    }

# ---- ML (raw sensor endpoint, kept for direct device calls) ----
class SensorResult(BaseModel):
    is_anomaly: bool
    risk_score: float
    label: str

@app.post("/ml/analyze", response_model=SensorResult)
def analyze_sensors(reading: SensorReading):
    score = movement_anomaly_score(reading)
    return SensorResult(is_anomaly=score > 0.6, risk_score=round(score, 3),
                         label="fall_or_impact" if score > 0.6 else "normal_activity")

class MLRiskPredictionIn(BaseModel):
    hour_of_day: Optional[int] = Field(None, ge=0, le=23, description="Hour of day (0-23)")
    is_weekend: Optional[int] = Field(None, ge=0, le=1, description="Weekend indicator (0 or 1)")
    speed_mps: Optional[float] = Field(None, ge=0.0, le=60.0, description="Speed in m/s")
    nearest_risk_zone_dist_m: Optional[float] = Field(None, ge=0.0, le=100000.0, description="Distance to nearest risk zone in meters")
    is_inside_risk_zone: Optional[int] = Field(None, ge=0, le=1, description="Whether inside risk zone (0 or 1)")
    accel_mag: Optional[float] = Field(None, ge=0.0, le=100.0, description="Accelerometer magnitude in m/s^2")
    jerk: Optional[float] = Field(None, ge=0.0, le=150.0, description="Acceleration jerk in m/s^3")
    gyro_mag: Optional[float] = Field(None, ge=0.0, le=50.0, description="Gyro magnitude in rad/s")
    step_freq: Optional[float] = Field(None, ge=0.0, le=10.0, description="Step frequency in steps/sec")
    stationary_seconds: Optional[float] = Field(None, ge=0.0, le=86400.0, description="Stationary stillness in seconds")
    dist_to_frequent_place_m: Optional[float] = Field(None, ge=0.0, le=100000.0, description="Distance to frequent safe place in meters")
    is_in_frequent_place: Optional[int] = Field(None, ge=0, le=1, description="Whether in frequent place (0 or 1)")
    route_deviation_m: Optional[float] = Field(None, ge=0.0, le=50000.0, description="Route deviation in meters")
    timestamp: Optional[datetime] = None

class MLRiskPredictionOut(BaseModel):
    anomaly_score: float
    risk_level: str
    is_anomaly: bool
    should_escalate: bool
    contributing_factors: List[Dict[str, Any]]
    model_version: str
    model_algorithm: str
    inference_timestamp: str

@app.post("/ml/risk-predict", response_model=MLRiskPredictionOut)
def ml_risk_predict(features: MLRiskPredictionIn):
    from risk_model import predict_risk
    raw_dict = {k: v for k, v in features.model_dump().items() if v is not None}
    res = predict_risk(raw_dict)
    return res.to_dict()

# ---- admin / web dashboard (anonymized aggregates) ----
@app.get("/admin/stats")
def admin_stats(admin: User = Depends(get_current_admin_user), db: Session = Depends(get_db)):
    total_users = db.query(User).count()
    total_incidents = db.query(Incident).count()
    total_sos = db.query(SOSAlert).filter(SOSAlert.status == "confirmed").count()
    by_level = {}
    for lvl in RISK_LEVELS:
        by_level[lvl] = db.query(Incident).filter(Incident.risk_level == lvl).count()
    return {
        "total_users": total_users,
        "total_incidents": total_incidents,
        "total_confirmed_sos": total_sos,
        "incidents_by_level": by_level,
        "risk_zones": db.query(RiskZone).count(),
    }


# ===========================================================================
# Risk Trend Analysis, Context-Aware Monitoring & Privacy Controls
# ===========================================================================

@app.get("/risk/history", response_model=RiskHistoryPaginatedOut)
def get_risk_history(
    page: int = 1,
    limit: int = 20,
    journey_id: Optional[int] = None,
    journey_client_id: Optional[str] = None,
    is_confirmed_incident: Optional[bool] = None,
    start_time: Optional[datetime] = None,
    end_time: Optional[datetime] = None,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db)
):
    page = max(1, page)
    limit = max(1, min(100, limit))

    query = db.query(Incident).filter(Incident.owner_id == user.id)
    if journey_id is not None:
        query = query.filter(Incident.journey_id == journey_id)
    if journey_client_id is not None:
        query = query.filter(Incident.journey_client_id == journey_client_id)
    if is_confirmed_incident is not None:
        query = query.filter(Incident.is_confirmed_incident == is_confirmed_incident)
    if start_time is not None:
        query = query.filter(Incident.timestamp >= start_time)
    if end_time is not None:
        query = query.filter(Incident.timestamp <= end_time)

    total_count = query.count()
    total_pages = math.ceil(total_count / limit) if total_count > 0 else 1
    offset = (page - 1) * limit
    records = query.order_by(Incident.timestamp.desc()).offset(offset).limit(limit).all()

    items = []
    for inc in records:
        factors = []
        if inc.factors_json:
            try:
                parsed = json.loads(inc.factors_json)
                if isinstance(parsed, list):
                    factors = parsed
                elif isinstance(parsed, dict):
                    factors = [{"name": k, "value": v} for k, v in parsed.items()]
            except Exception:
                factors = []

        dq_obj = None
        if inc.data_quality_json:
            try:
                dq_obj = json.loads(inc.data_quality_json)
            except Exception:
                dq_obj = None

        score = inc.risk_score or 0.0
        if score < 0.35:
            cat = "LOW"
        elif score < 0.65:
            cat = "MODERATE"
        elif score < 0.85:
            cat = "HIGH"
        else:
            cat = "CRITICAL"

        summary_exp = (
            f"{'Confirmed emergency incident' if inc.is_confirmed_incident else 'Continuous estimated risk assessment'}: "
            f"{inc.kind} with risk score {score:.2f} ({inc.risk_level or cat})"
        )

        items.append(RiskHistoryItemOut(
            id=inc.id,
            client_id=inc.client_id,
            timestamp=inc.timestamp,
            risk_score=score,
            risk_level=inc.risk_level or level_from_score(score),
            risk_category=cat,
            is_confirmed_incident=bool(inc.is_confirmed_incident),
            event_classification=inc.event_classification,
            journey_id=inc.journey_id,
            journey_client_id=inc.journey_client_id,
            lat=inc.lat,
            lng=inc.lng,
            factors=factors,
            summary_explanation=summary_exp,
            data_quality=dq_obj,
            safety_disclaimer=inc.safety_disclaimer or (
                "Safety Notice: A high risk score indicates an elevated statistical anomaly and "
                "environmental hazard level, NOT proof that an assault, physical emergency, or crime has occurred. "
                "Automated risk scores must never replace human verification or block emergency response."
            )
        ))

    return RiskHistoryPaginatedOut(
        items=items,
        total_count=total_count,
        page=page,
        limit=limit,
        total_pages=total_pages,
        has_next=page < total_pages,
        has_prev=page > 1
    )


@app.get("/risk/trends", response_model=RiskTrendsOut)
def get_risk_trends(
    timeframe: str = "7d",  # 24h, 7d, 30d, all
    journey_id: Optional[int] = None,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db)
):
    now = datetime.utcnow()
    tf = timeframe.lower()
    if tf == "24h":
        start_time = now - timedelta(hours=24)
        bucket_seconds = 3600  # 1 hour
    elif tf == "7d":
        start_time = now - timedelta(days=7)
        bucket_seconds = 86400  # 1 day
    elif tf == "30d":
        start_time = now - timedelta(days=30)
        bucket_seconds = 86400  # 1 day
    else:  # "all"
        start_time = now - timedelta(days=365)
        bucket_seconds = 86400 * 7  # 1 week

    query = db.query(Incident).filter(Incident.owner_id == user.id, Incident.timestamp >= start_time)
    if journey_id is not None:
        query = query.filter(Incident.journey_id == journey_id)

    incidents = query.order_by(Incident.timestamp.asc()).all()

    # Handle empty history gracefully
    if not incidents:
        return RiskTrendsOut(
            timeframe=timeframe,
            start_time=start_time,
            end_time=now,
            summary=RiskTrendSummary(
                total_assessments=0,
                confirmed_incidents_count=0,
                average_risk_score=0.0,
                max_risk_score=0.0,
                min_risk_score=0.0,
                risk_velocity_per_hour=0.0,
                high_risk_intervals_count=0,
                predominant_risk_category="LOW"
            ),
            timeline_buckets=[],
            journey_trends=[]
        )

    total_assessments = 0
    confirmed_incidents_count = 0
    scores = []
    high_risk_intervals = 0

    for inc in incidents:
        sc = inc.risk_score or 0.0
        scores.append(sc)
        if inc.is_confirmed_incident:
            confirmed_incidents_count += 1
        else:
            total_assessments += 1
        if sc >= 0.6:
            high_risk_intervals += 1

    avg_score = round(float(np.mean(scores)), 3) if scores else 0.0
    max_score = round(float(np.max(scores)), 3) if scores else 0.0
    min_score = round(float(np.min(scores)), 3) if scores else 0.0

    # Risk velocity: change in score over time window in hours
    if len(scores) >= 2:
        t_first = incidents[0].timestamp
        t_last = incidents[-1].timestamp
        dt_hours = max(0.1, (t_last - t_first).total_seconds() / 3600.0)
        q = max(1, len(scores) // 4)
        v_diff = float(np.mean(scores[-q:])) - float(np.mean(scores[:q]))
        velocity = round(float(v_diff / dt_hours), 4)
    else:
        velocity = 0.0

    predom_cat = "LOW"
    if avg_score >= 0.85:
        predom_cat = "CRITICAL"
    elif avg_score >= 0.65:
        predom_cat = "HIGH"
    elif avg_score >= 0.35:
        predom_cat = "MODERATE"

    summary = RiskTrendSummary(
        total_assessments=total_assessments,
        confirmed_incidents_count=confirmed_incidents_count,
        average_risk_score=avg_score,
        max_risk_score=max_score,
        min_risk_score=min_score,
        risk_velocity_per_hour=velocity,
        high_risk_intervals_count=high_risk_intervals,
        predominant_risk_category=predom_cat
    )

    # 2. Timeline Bucketing (Single-pass O(N) aggregation)
    buckets_map: Dict[int, Dict[str, Any]] = {}
    for inc in incidents:
        ts_sec = inc.timestamp.timestamp()
        bucket_idx = int(ts_sec // bucket_seconds)
        if bucket_idx not in buckets_map:
            b_start = datetime.utcfromtimestamp(bucket_idx * bucket_seconds)
            b_end = b_start + timedelta(seconds=bucket_seconds)
            buckets_map[bucket_idx] = {
                "start": b_start,
                "end": b_end,
                "scores": [],
                "confirmed": 0,
                "assessments": 0,
                "factors": set()
            }
        b = buckets_map[bucket_idx]
        b["scores"].append(inc.risk_score or 0.0)
        if inc.is_confirmed_incident:
            b["confirmed"] += 1
        else:
            b["assessments"] += 1
        if inc.factors_json:
            try:
                p = json.loads(inc.factors_json)
                if isinstance(p, list):
                    for item in p:
                        if isinstance(item, dict) and "name" in item:
                            b["factors"].add(str(item["name"]))
                elif isinstance(p, dict):
                    for k in p.keys():
                        b["factors"].add(str(k))
            except Exception:
                pass

    timeline_buckets = []
    for b_idx in sorted(buckets_map.keys()):
        b = buckets_map[b_idx]
        b_scores = b["scores"]
        b_avg = round(float(np.mean(b_scores)), 3) if b_scores else 0.0
        b_max = round(float(np.max(b_scores)), 3) if b_scores else 0.0
        b_lvl = level_from_score(b_avg)
        timeline_buckets.append(RiskTimelineBucket(
            bucket_start=b["start"],
            bucket_end=b["end"],
            avg_risk_score=b_avg,
            max_risk_score=b_max,
            assessment_count=b["assessments"],
            confirmed_incidents=b["confirmed"],
            predominant_level=b_lvl,
            top_factors=list(b["factors"])[:5]
        ))

    # 3. Journey Trends
    journey_map: Dict[int, Dict[str, Any]] = {}
    for inc in incidents:
        if inc.journey_id:
            jid = inc.journey_id
            if jid not in journey_map:
                journey_map[jid] = {"scores": [], "confirmed": 0, "deviations": 0, "client_id": inc.journey_client_id}
            journey_map[jid]["scores"].append(inc.risk_score or 0.0)
            if inc.is_confirmed_incident:
                journey_map[jid]["confirmed"] += 1
            if inc.kind and "deviation" in inc.kind.lower():
                journey_map[jid]["deviations"] += 1

    journey_trends = []
    for jid, jdata in journey_map.items():
        j_rec = db.query(Journey).filter(Journey.id == jid).first()
        j_scores = jdata["scores"]
        j_avg = round(float(np.mean(j_scores)), 3) if j_scores else 0.0
        j_max = round(float(np.max(j_scores)), 3) if j_scores else 0.0
        journey_trends.append(JourneyTrendSummary(
            journey_id=jid,
            client_id=jdata["client_id"] or (j_rec.client_id if j_rec else None),
            started_at=j_rec.started_at if j_rec else incidents[0].timestamp,
            status=j_rec.status if j_rec else "completed",
            avg_risk=j_avg,
            max_risk=j_max,
            route_deviation_events=jdata["deviations"],
            confirmed_incidents=jdata["confirmed"]
        ))

    return RiskTrendsOut(
        timeframe=timeframe,
        start_time=start_time,
        end_time=now,
        summary=summary,
        timeline_buckets=timeline_buckets,
        journey_trends=journey_trends
    )


@app.get("/monitoring/config", response_model=MonitoringConfigOut)
def get_monitoring_config(user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    setting = db.query(UserMonitoringSetting).filter(UserMonitoringSetting.user_id == user.id).first()
    if not setting:
        setting = UserMonitoringSetting(user_id=user.id)
        db.add(setting)
        db.commit()
        db.refresh(setting)

    # Determine context & active journey state
    active_j = db.query(Journey).filter(Journey.owner_id == user.id, Journey.status == "active").order_by(Journey.started_at.desc()).first()
    now_hour = datetime.utcnow().hour
    is_night = (now_hour >= 22 or now_hour < 5)

    state = "NO_JOURNEY"
    if active_j:
        if active_j.last_lat is not None and active_j.last_lng is not None:
            dev_dist = haversine_m(active_j.last_lat, active_j.last_lng, active_j.dest_lat, active_j.dest_lng)
            orig_dest_dist = haversine_m(active_j.origin_lat, active_j.origin_lng, active_j.dest_lat, active_j.dest_lng)
            if dev_dist > orig_dest_dist + active_j.max_deviation_m:
                state = "ACTIVE_OFF_ROUTE"
            elif is_night:
                state = "NOCTURNAL_HAZARD"
            else:
                state = "ACTIVE_ON_ROUTE"
        elif is_night:
            state = "NOCTURNAL_HAZARD"
        else:
            state = "ACTIVE_ON_ROUTE"
    elif is_night:
        state = "NOCTURNAL_HAZARD"
    else:
        state = "NO_JOURNEY"

    # Dynamic adaptive interval
    if state == "ACTIVE_OFF_ROUTE":
        curr_interval = setting.deviated_interval_s
    elif state == "NOCTURNAL_HAZARD":
        curr_interval = setting.night_interval_s
    elif state == "ACTIVE_ON_ROUTE":
        curr_interval = setting.journey_interval_s
    else:
        curr_interval = setting.idle_interval_s

    # Sensor duty cycle configuration
    duty_cycle = {
        "gps_mode": "HIGH_ACCURACY_CONTINUOUS" if state in ["ACTIVE_OFF_ROUTE", "NOCTURNAL_HAZARD"] else ("BALANCED_INTERVAL" if state == "ACTIVE_ON_ROUTE" else "PASSIVE_GEOFENCE"),
        "accelerometer_hz": 50 if state in ["ACTIVE_OFF_ROUTE", "ACTIVE_ON_ROUTE"] else 10,
        "audio_monitoring_mode": "CONTINUOUS" if (state in ["ACTIVE_OFF_ROUTE", "NOCTURNAL_HAZARD"] and setting.profile == "HIGH_VIGILANCE") else "DUTY_CYCLED_10S_PER_MIN",
        "battery_preservation_tier": "AGGRESSIVE" if setting.profile == "BATTERY_SAVER" else ("MINIMAL" if setting.profile == "HIGH_VIGILANCE" else "STANDARD")
    }

    return MonitoringConfigOut(
        profile=setting.profile,
        journey_state=state,
        current_polling_interval_s=curr_interval,
        idle_interval_s=setting.idle_interval_s,
        journey_interval_s=setting.journey_interval_s,
        deviated_interval_s=setting.deviated_interval_s,
        night_interval_s=setting.night_interval_s,
        retention_days=setting.retention_days,
        sensor_duty_cycle=duty_cycle
    )


@app.put("/monitoring/config", response_model=MonitoringConfigOut)
def update_monitoring_config(payload: MonitoringConfigIn, user: User = Depends(get_current_user), db: Session = Depends(get_db)):
    setting = db.query(UserMonitoringSetting).filter(UserMonitoringSetting.user_id == user.id).first()
    if not setting:
        setting = UserMonitoringSetting(user_id=user.id)
        db.add(setting)

    prof = payload.profile.upper()
    if prof in ["BATTERY_SAVER", "BALANCED", "HIGH_VIGILANCE", "CUSTOM"]:
        setting.profile = prof

    if prof == "BATTERY_SAVER":
        setting.idle_interval_s = 300
        setting.journey_interval_s = 45
        setting.deviated_interval_s = 15
        setting.night_interval_s = 30
    elif prof == "HIGH_VIGILANCE":
        setting.idle_interval_s = 30
        setting.journey_interval_s = 10
        setting.deviated_interval_s = 3
        setting.night_interval_s = 5
    elif prof == "BALANCED":
        setting.idle_interval_s = 120
        setting.journey_interval_s = 20
        setting.deviated_interval_s = 5
        setting.night_interval_s = 10

    # Custom overrides if provided
    if payload.idle_interval_s is not None:
        setting.idle_interval_s = max(5, payload.idle_interval_s)
        setting.profile = "CUSTOM"
    if payload.journey_interval_s is not None:
        setting.journey_interval_s = max(2, payload.journey_interval_s)
        setting.profile = "CUSTOM"
    if payload.deviated_interval_s is not None:
        setting.deviated_interval_s = max(1, payload.deviated_interval_s)
        setting.profile = "CUSTOM"
    if payload.night_interval_s is not None:
        setting.night_interval_s = max(2, payload.night_interval_s)
        setting.profile = "CUSTOM"
    if payload.retention_days is not None:
        setting.retention_days = max(1, min(365, payload.retention_days))

    setting.updated_at = datetime.utcnow()
    db.commit()
    db.refresh(setting)
    return get_monitoring_config(user=user, db=db)


@app.delete("/risk/history", response_model=HistoryDeleteOut)
def delete_risk_history(
    keep_confirmed_incidents: bool = True,
    purge_all: bool = False,
    journey_id: Optional[int] = None,
    before_date: Optional[datetime] = None,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db)
):
    query = db.query(Incident).filter(Incident.owner_id == user.id)
    if journey_id is not None:
        query = query.filter(Incident.journey_id == journey_id)
    if before_date is not None:
        query = query.filter(Incident.timestamp < before_date)

    if purge_all:
        deleted_count = query.delete(synchronize_session=False)
        preserved_count = 0
    elif keep_confirmed_incidents:
        preserved_count = query.filter(Incident.is_confirmed_incident == True).count()
        deleted_count = query.filter(Incident.is_confirmed_incident == False).delete(synchronize_session=False)
    else:
        deleted_count = query.delete(synchronize_session=False)
        preserved_count = 0

    db.commit()
    return HistoryDeleteOut(
        deleted_assessments_count=deleted_count,
        preserved_confirmed_incidents_count=preserved_count,
        message=f"Privacy operation completed. Deleted {deleted_count} risk telemetry records while preserving {preserved_count} confirmed safety incidents."
    )


@app.post("/risk/retention/prune", response_model=RetentionPruneOut)
def prune_risk_retention(
    retention_days_override: Optional[int] = None,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db)
):
    setting = db.query(UserMonitoringSetting).filter(UserMonitoringSetting.user_id == user.id).first()
    days = retention_days_override if retention_days_override is not None else (setting.retention_days if setting else 90)
    cutoff = datetime.utcnow() - timedelta(days=days)

    # Prune only non-confirmed risk estimates older than cutoff
    pruned = (
        db.query(Incident)
        .filter(
            Incident.owner_id == user.id,
            Incident.timestamp < cutoff,
            Incident.is_confirmed_incident == False
        )
        .delete(synchronize_session=False)
    )
    db.commit()
    return RetentionPruneOut(
        pruned_assessments_count=pruned,
        retention_days=days,
        cutoff_date=cutoff,
        message=f"Pruned {pruned} risk assessment records older than {days} days ({cutoff.strftime('%Y-%m-%d')}). Confirmed safety incidents preserved."
    )


# ===========================================================================
# Safe Optional Personalization Endpoints
# ===========================================================================

@app.get("/personalization/profile", response_model=PersonalizationProfileOut)
def get_personalization_profile(
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db)
):
    from personalized_risk_scorer import (
        DATA_PRIVACY_POLICY, MIN_OBSERVATIONS_FOR_BASELINE,
        MIN_ACTIVE_DAYS_FOR_BASELINE, RobustBaselineStats,
        UserPersonalizationProfile, STATUS_DISABLED
    )
    setting = db.query(UserPersonalizationSetting).filter(UserPersonalizationSetting.user_id == user.id).first()
    if not setting:
        setting = UserPersonalizationSetting(user_id=user.id)
        db.add(setting)
        db.commit()
        db.refresh(setting)

    try:
        stats = json.loads(setting.baseline_stats_json or "{}")
    except Exception:
        stats = {}

    profile = UserPersonalizationProfile(
        user_id=user.id,
        enabled=setting.enabled,
        consent_given=setting.consent_given,
        consent_timestamp=setting.consent_timestamp.isoformat() if setting.consent_timestamp else None,
        data_policy_version=setting.data_policy_version,
        observation_count=setting.observation_count,
        active_days=setting.active_days,
        status=setting.status,
        confidence_score=setting.confidence_score,
        baseline_stats=RobustBaselineStats.from_dict(stats)
    )
    profile.refresh_status_and_confidence()

    # Create safe privacy-preserving summary (NO coordinates, NO addresses)
    b_stats = profile.baseline_stats
    summary = {
        "speed_median_mps": round(b_stats.speed_median_mps, 2),
        "speed_iqr_mps": round(b_stats.speed_iqr_mps, 2),
        "step_freq_median_hz": round(b_stats.step_freq_median_hz, 2),
        "frequent_active_hours": b_stats.frequent_hours,
        "first_observed_at": b_stats.first_observed_at,
        "last_observed_at": b_stats.last_observed_at
    }

    return PersonalizationProfileOut(
        enabled=profile.enabled,
        consent_given=profile.consent_given,
        consent_timestamp=profile.consent_timestamp,
        status=profile.status,
        confidence_score=profile.confidence_score,
        observation_count=profile.observation_count,
        active_days=profile.active_days,
        min_observations_required=MIN_OBSERVATIONS_FOR_BASELINE,
        min_days_required=MIN_ACTIVE_DAYS_FOR_BASELINE,
        baseline_summary=summary,
        data_policy_notice=DATA_PRIVACY_POLICY,
        data_policy_version=profile.data_policy_version
    )


@app.put("/personalization/settings", response_model=PersonalizationProfileOut)
def update_personalization_settings(
    payload: PersonalizationSettingsIn,
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db)
):
    from personalized_risk_scorer import (
        DATA_PRIVACY_POLICY, MIN_OBSERVATIONS_FOR_BASELINE,
        MIN_ACTIVE_DAYS_FOR_BASELINE, RobustBaselineStats,
        UserPersonalizationProfile, STATUS_DISABLED, STATUS_COLLECTING
    )
    setting = db.query(UserPersonalizationSetting).filter(UserPersonalizationSetting.user_id == user.id).first()
    if not setting:
        setting = UserPersonalizationSetting(user_id=user.id)
        db.add(setting)

    setting.enabled = payload.enabled
    setting.consent_given = payload.consent_given
    if payload.consent_given and not setting.consent_timestamp:
        setting.consent_timestamp = datetime.utcnow()
    elif not payload.consent_given:
        setting.consent_timestamp = None
        setting.enabled = False

    setting.updated_at = datetime.utcnow()

    # Re-evaluate status
    try:
        stats = json.loads(setting.baseline_stats_json or "{}")
    except Exception:
        stats = {}

    profile = UserPersonalizationProfile(
        user_id=user.id,
        enabled=setting.enabled,
        consent_given=setting.consent_given,
        consent_timestamp=setting.consent_timestamp.isoformat() if setting.consent_timestamp else None,
        data_policy_version=setting.data_policy_version,
        observation_count=setting.observation_count,
        active_days=setting.active_days,
        status=setting.status,
        confidence_score=setting.confidence_score,
        baseline_stats=RobustBaselineStats.from_dict(stats)
    )
    profile.refresh_status_and_confidence()
    setting.status = profile.status
    setting.confidence_score = profile.confidence_score
    db.commit()
    db.refresh(setting)

    b_stats = profile.baseline_stats
    summary = {
        "speed_median_mps": round(b_stats.speed_median_mps, 2),
        "speed_iqr_mps": round(b_stats.speed_iqr_mps, 2),
        "step_freq_median_hz": round(b_stats.step_freq_median_hz, 2),
        "frequent_active_hours": b_stats.frequent_hours,
        "first_observed_at": b_stats.first_observed_at,
        "last_observed_at": b_stats.last_observed_at
    }

    return PersonalizationProfileOut(
        enabled=profile.enabled,
        consent_given=profile.consent_given,
        consent_timestamp=profile.consent_timestamp,
        status=profile.status,
        confidence_score=profile.confidence_score,
        observation_count=profile.observation_count,
        active_days=profile.active_days,
        min_observations_required=MIN_OBSERVATIONS_FOR_BASELINE,
        min_days_required=MIN_ACTIVE_DAYS_FOR_BASELINE,
        baseline_summary=summary,
        data_policy_notice=DATA_PRIVACY_POLICY,
        data_policy_version=profile.data_policy_version
    )


@app.post("/personalization/reset", response_model=PersonalizationResetOut)
def reset_personalization_profile(
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db)
):
    from personalized_risk_scorer import PersonalBaselineManager
    clean_profile = PersonalBaselineManager.reset_profile(user.id)

    setting = db.query(UserPersonalizationSetting).filter(UserPersonalizationSetting.user_id == user.id).first()
    if not setting:
        setting = UserPersonalizationSetting(user_id=user.id)
        db.add(setting)

    setting.enabled = clean_profile.enabled
    setting.consent_given = clean_profile.consent_given
    setting.consent_timestamp = None
    setting.observation_count = 0
    setting.active_days = 0
    setting.status = clean_profile.status
    setting.confidence_score = 0.0
    setting.baseline_stats_json = "{}"
    setting.updated_at = datetime.utcnow()
    db.commit()

    return PersonalizationResetOut(
        message="Personalized behavioral baseline successfully reset. All learned statistical patterns have been deleted.",
        status=clean_profile.status,
        confidence_score=0.0
    )


@app.post("/personalization/calibrate", response_model=PersonalizationProfileOut)
def calibrate_personalization_from_history(
    user: User = Depends(get_current_user),
    db: Session = Depends(get_db)
):
    from personalized_risk_scorer import (
        PersonalBaselineManager, UserPersonalizationProfile,
        RobustBaselineStats, RiskScoringInput, DATA_PRIVACY_POLICY,
        MIN_OBSERVATIONS_FOR_BASELINE, MIN_ACTIVE_DAYS_FOR_BASELINE
    )
    setting = db.query(UserPersonalizationSetting).filter(UserPersonalizationSetting.user_id == user.id).first()
    if not setting or not setting.consent_given or not setting.enabled:
        raise HTTPException(
            status_code=400,
            detail="Cannot calibrate: Personalization consent and feature must be enabled first."
        )

    # Fetch past non-incident location telemetry to build baseline
    pings = (
        db.query(LocationPing)
        .filter(LocationPing.owner_id == user.id)
        .order_by(LocationPing.timestamp.asc())
        .limit(300)
        .all()
    )

    profile = UserPersonalizationProfile(
        user_id=user.id,
        enabled=True,
        consent_given=True,
        consent_timestamp=setting.consent_timestamp.isoformat() if setting.consent_timestamp else datetime.utcnow().isoformat(),
        observation_count=0,
        active_days=0,
        baseline_stats=RobustBaselineStats()
    )

    for p in pings:
        inp = RiskScoringInput(
            lat=p.lat,
            lng=p.lng,
            speed_mps=p.speed_mps,
            timestamp=p.timestamp,
            hour_of_day=p.timestamp.hour if p.timestamp else 12
        )
        PersonalBaselineManager.update_profile_with_observation(profile, inp, estimated_risk=0.15, obs_time=p.timestamp)

    setting.observation_count = profile.observation_count
    setting.active_days = profile.active_days
    setting.status = profile.status
    setting.confidence_score = profile.confidence_score
    setting.baseline_stats_json = json.dumps(profile.baseline_stats.to_dict())
    setting.updated_at = datetime.utcnow()
    db.commit()
    db.refresh(setting)

    b_stats = profile.baseline_stats
    summary = {
        "speed_median_mps": round(b_stats.speed_median_mps, 2),
        "speed_iqr_mps": round(b_stats.speed_iqr_mps, 2),
        "step_freq_median_hz": round(b_stats.step_freq_median_hz, 2),
        "frequent_active_hours": b_stats.frequent_hours,
        "first_observed_at": b_stats.first_observed_at,
        "last_observed_at": b_stats.last_observed_at
    }

    return PersonalizationProfileOut(
        enabled=profile.enabled,
        consent_given=profile.consent_given,
        consent_timestamp=profile.consent_timestamp,
        status=profile.status,
        confidence_score=profile.confidence_score,
        observation_count=profile.observation_count,
        active_days=profile.active_days,
        min_observations_required=MIN_OBSERVATIONS_FOR_BASELINE,
        min_days_required=MIN_ACTIVE_DAYS_FOR_BASELINE,
        baseline_summary=summary,
        data_policy_notice=DATA_PRIVACY_POLICY,
        data_policy_version=profile.data_policy_version
    )

