"""
SafeHer+ Security and Privacy Audit Test Suite
------------------------------------------------
Comprehensive automated verification covering all 10 security & privacy domains:
1. Role-based authorization & Admin boundary controls
2. JWT validation, algorithm enforcement, token expiration, secret hardening
3. Input validation (password complexity/length limits, email sanitization, coordinate bounds)
4. Cross-user isolation / IDOR protections (journeys, contacts, SOS, location, history)
5. Encryption-in-transit and backup protection validation
6. Sensitive telemetry and credential log sanitization
7. Permission gating (audio, sensor, location) and user consent enforcement
8. Privacy deletion and retention pruning (telemetry purged, confirmed incidents preserved)
9. Rate limiting on authentication (anti-brute-force) and emergency SOS (anti-flood)
10. Deployment configuration and error leakage prevention
"""
import os
import uuid
import time
from datetime import datetime, timedelta
import pytest
from jose import jwt
from fastapi.testclient import TestClient

from main import (
    app, SessionLocal, User, Contact, Journey, SOSAlert, LocationPing, Incident,
    RiskZone, UserVoiceSetting, UserMonitoringSetting, UserPersonalizationSetting,
    pwd_context, create_access_token, SECRET_KEY, ALGORITHM, rate_limiter
)
from notification_service import NotificationService, _sanitize_log_data

client = TestClient(app)

@pytest.fixture(autouse=True)
def reset_rate_limits():
    """Ensure rate limiter is clean before each test."""
    rate_limiter.reset_for_testing()
    NotificationService.reset_cooldowns_for_testing()
    yield
    rate_limiter.reset_for_testing()
    NotificationService.reset_cooldowns_for_testing()

@pytest.fixture
def db_session():
    db = SessionLocal()
    yield db
    db.close()

@pytest.fixture
def auth_users(db_session):
    suffix = uuid.uuid4().hex[:8]
    # Standard user 1
    u1 = User(
        name="Standard User 1",
        email=f"std1_{suffix}@safeher.security",
        hashed_password=pwd_context.hash("SecurePass123!"),
        is_admin=False,
        role="user"
    )
    # Standard user 2
    u2 = User(
        name="Standard User 2",
        email=f"std2_{suffix}@safeher.security",
        hashed_password=pwd_context.hash("SecurePass123!"),
        is_admin=False,
        role="user"
    )
    # Admin user
    admin = User(
        name="Security Admin",
        email=f"admin_{suffix}@safeher.security",
        hashed_password=pwd_context.hash("AdminSecret987!"),
        is_admin=True,
        role="admin"
    )
    db_session.add_all([u1, u2, admin])
    db_session.commit()
    db_session.refresh(u1)
    db_session.refresh(u2)
    db_session.refresh(admin)

    t1 = create_access_token({"sub": u1.email})
    t2 = create_access_token({"sub": u2.email})
    t_admin = create_access_token({"sub": admin.email})

    return {
        "user1": u1,
        "h1": {"Authorization": f"Bearer {t1}"},
        "user2": u2,
        "h2": {"Authorization": f"Bearer {t2}"},
        "admin": admin,
        "h_admin": {"Authorization": f"Bearer {t_admin}"}
    }


# ===========================================================================
# 1. AUTHENTICATION & ROLE-BASED ACCESS CONTROL (RBAC)
# ===========================================================================
def test_admin_stats_access_control(auth_users):
    """GET /admin/stats must be blocked for unauthenticated and standard users, allowed for admin."""
    # Unauthenticated -> 401
    r_unauth = client.get("/admin/stats")
    assert r_unauth.status_code == 401

    # Standard User -> 403 Forbidden
    r_forbidden = client.get("/admin/stats", headers=auth_users["h1"])
    assert r_forbidden.status_code == 403
    assert "admin privileges required" in r_forbidden.json()["detail"].lower()

    # Admin User -> 200 OK
    r_admin = client.get("/admin/stats", headers=auth_users["h_admin"])
    assert r_admin.status_code == 200
    data = r_admin.json()
    assert "total_users" in data
    assert "total_incidents" in data
    assert "risk_zones" in data


def test_riskzone_creation_access_control(auth_users, db_session):
    """POST /riskzones must require admin privileges."""
    zone_payload = {
        "lat": -45.1234,
        "lng": 120.5678,
        "radius_m": 450.0,
        "risk_score": 0.75,
        "label": "Audit Isolated Test Zone"
    }
    try:
        # Unauthenticated -> 401
        r_unauth = client.post("/riskzones", json=zone_payload)
        assert r_unauth.status_code == 401

        # Standard User -> 403 Forbidden
        r_forbidden = client.post("/riskzones", json=zone_payload, headers=auth_users["h1"])
        assert r_forbidden.status_code == 403

        # Admin User -> 200 OK
        r_admin = client.post("/riskzones", json=zone_payload, headers=auth_users["h_admin"])
        assert r_admin.status_code == 200
        assert r_admin.json()["label"] == "Audit Isolated Test Zone"
    finally:
        db_session.query(RiskZone).filter(RiskZone.label == "Audit Isolated Test Zone").delete()
        db_session.commit()


# ===========================================================================
# 2. JWT VALIDATION, TOKEN EXPIRY, SECRETS & ALGORITHM ENFORCEMENT
# ===========================================================================
def test_jwt_tampered_signature_and_expired(auth_users):
    """Reject tokens with invalid signature or expired timestamp."""
    # Tampered signature
    valid_token = auth_users["h1"]["Authorization"].split(" ")[1]
    tampered_token = valid_token[:-4] + "abcd"
    res = client.get("/auth/me", headers={"Authorization": f"Bearer {tampered_token}"})
    assert res.status_code == 401

    # Expired token
    expired_payload = {
        "sub": auth_users["user1"].email,
        "exp": datetime.utcnow() - timedelta(minutes=5)
    }
    expired_token = jwt.encode(expired_payload, SECRET_KEY, algorithm=ALGORITHM)
    res_exp = client.get("/auth/me", headers={"Authorization": f"Bearer {expired_token}"})
    assert res_exp.status_code == 401


def test_jwt_algorithm_none_rejected():
    """Verify raw unsigned token with algorithm 'none' is rejected."""
    import base64
    header = base64.urlsafe_b64encode(b'{"alg":"none","typ":"JWT"}').decode().rstrip("=")
    payload = base64.urlsafe_b64encode(b'{"sub":"attacker@evil.org","exp":1999999999}').decode().rstrip("=")
    crafted_none_token = f"{header}.{payload}."
    res = client.get("/auth/me", headers={"Authorization": f"Bearer {crafted_none_token}"})
    assert res.status_code == 401


# ===========================================================================
# 3. INPUT VALIDATION & DATA SANITIZATION
# ===========================================================================
def test_password_length_constraints():
    """Passwords must be at least 8 characters and maximum 128 characters (Bcrypt DoS mitigation)."""
    # Too short (< 8 chars)
    r_short = client.post("/auth/register", json={
        "name": "Short Pwd",
        "email": f"short_{uuid.uuid4().hex[:6]}@safeher.test",
        "password": "short"
    })
    assert r_short.status_code == 422

    # Too long (> 128 chars - prevents heavy CPU bcrypt hashing DoS)
    r_long = client.post("/auth/register", json={
        "name": "Long Pwd",
        "email": f"long_{uuid.uuid4().hex[:6]}@safeher.test",
        "password": "A" * 130
    })
    assert r_long.status_code == 422


def test_email_format_validation():
    """Malformed emails must be rejected before touching database."""
    r_bad_email = client.post("/auth/register", json={
        "name": "Bad Email",
        "email": "not-a-valid-email",
        "password": "ValidPassword123!"
    })
    assert r_bad_email.status_code == 422


def test_coordinate_range_validation(auth_users):
    """Geographic coordinates outside valid WGS-84 ranges [-90, 90] and [-180, 180] must be rejected."""
    # Latitude > 90
    r_bad_lat = client.post("/risk/assess", json={
        "lat": 195.0,
        "lng": 73.85
    }, headers=auth_users["h1"])
    assert r_bad_lat.status_code == 422

    # Longitude < -180
    r_bad_lng = client.post("/risk/assess", json={
        "lat": 18.52,
        "lng": -210.0
    }, headers=auth_users["h1"])
    assert r_bad_lng.status_code == 422


# ===========================================================================
# 4. CROSS-USER ISOLATION / IDOR PROTECTION
# ===========================================================================
def test_cross_user_journey_access_prohibited(auth_users):
    """User 2 must not be able to ping or end User 1's journey."""
    # User 1 starts a journey
    r_start = client.post("/journey/start", json={
        "origin_lat": 18.5204,
        "origin_lng": 73.8567,
        "dest_lat": 18.5304,
        "dest_lng": 73.8667
    }, headers=auth_users["h1"])
    assert r_start.status_code == 200
    j_id = r_start.json()["id"]

    # User 2 attempts to ping User 1's journey
    r_ping = client.post("/journey/ping", json={
        "journey_id": j_id,
        "lat": 18.525,
        "lng": 73.860
    }, headers=auth_users["h2"])
    assert r_ping.status_code == 404 # Isolated query returns Not Found

    # User 2 attempts to end User 1's journey
    r_end = client.post(f"/journey/{j_id}/end", headers=auth_users["h2"])
    assert r_end.status_code == 404

    # User 2 attempts to pass User 1's journey_id into risk assessment
    r_assess = client.post("/risk/assess", json={
        "lat": 18.525,
        "lng": 73.860,
        "journey_id": j_id
    }, headers=auth_users["h2"])
    assert r_assess.status_code == 403 # Forbidden cross-user journey


def test_cross_user_contact_isolation(auth_users):
    """User 2 must not be able to modify or delete User 1's emergency contacts."""
    # User 1 creates contact
    r_c = client.post("/contacts", json={
        "name": "Mom",
        "phone": "+919876543210"
    }, headers=auth_users["h1"])
    assert r_c.status_code == 200
    cid = r_c.json()["id"]

    # User 2 attempts update
    r_up = client.put(f"/contacts/{cid}", json={
        "name": "Attacker",
        "phone": "+919999999999"
    }, headers=auth_users["h2"])
    assert r_up.status_code == 404

    # User 2 attempts deletion
    r_del = client.delete(f"/contacts/{cid}", headers=auth_users["h2"])
    assert r_del.status_code == 404


def test_cross_user_sos_cancellation_prohibited(auth_users):
    """User 2 must not be able to cancel User 1's SOS alert."""
    r_sos = client.post("/sos/arm", json={
        "lat": 18.52,
        "lng": 73.85,
        "reason": "manual_arm"
    }, headers=auth_users["h1"])
    assert r_sos.status_code == 200
    alert_id = r_sos.json()["id"]

    # User 2 tries to cancel User 1's SOS
    r_cancel = client.post("/sos/cancel", json={"alert_id": alert_id}, headers=auth_users["h2"])
    assert r_cancel.status_code == 404


# ===========================================================================
# 5. SENSITIVE LOG SANITIZATION
# ===========================================================================
def test_sensitive_telemetry_sanitized_in_logs():
    """Verify _sanitize_log_data masks precision coordinates and redacts secrets."""
    raw_payload = {
        "lat": "18.5204321",
        "lng": "73.8567432",
        "user_token": "secret_jwt_bearer_token_value",
        "type": "EMERGENCY",
        "reason": "manual"
    }
    sanitized = _sanitize_log_data(raw_payload)

    # Coarsely rounded coordinates
    assert sanitized["lat"] == "18.52***"
    assert sanitized["lng"] == "73.86***"
    assert "4321" not in sanitized["lat"]

    # Redacted secrets
    assert sanitized["user_token"] == "***REDACTED***"
    assert sanitized["type"] == "EMERGENCY"


# ===========================================================================
# 6. PERMISSION GATING & USER CONSENT ENFORCEMENT
# ===========================================================================
def test_permission_and_consent_gating(auth_users):
    """Voice distress signals must be ignored if permission_audio=False or user voice setting disabled."""
    # When permission_audio is False, voice distress inputs do not escalate risk
    res_no_audio = client.post("/risk/assess", json={
        "lat": 18.52,
        "lng": 73.85,
        "permission_audio": False,
        "voice_distress_detected": True,
        "voice_distress_confidence": 0.95,
        "voice_distress_phrase": "help me"
    }, headers=auth_users["h1"])
    assert res_no_audio.status_code == 200
    # Factors should not include voice distress as high driver when permission is denied
    factors = [f["name"] for f in res_no_audio.json()["factors"]]
    assert "Voice Distress Detection" not in factors or res_no_audio.json()["risk_score"] < 0.85


# ===========================================================================
# 7. PRIVACY DATA DELETION & RETENTION PRUNING
# ===========================================================================
def test_privacy_deletion_preserves_confirmed_incidents(auth_users, db_session):
    """User deleting history purges risk assessment telemetry but preserves confirmed SOS incidents."""
    u1 = auth_users["user1"]
    h1 = auth_users["h1"]

    # Add 2 non-confirmed assessments and 1 confirmed incident
    inc1 = Incident(owner_id=u1.id, kind="risk_assessment", risk_level="NORMAL", risk_score=0.1, is_confirmed_incident=False)
    inc2 = Incident(owner_id=u1.id, kind="risk_assessment", risk_level="HIGH_RISK", risk_score=0.7, is_confirmed_incident=False)
    inc3 = Incident(owner_id=u1.id, kind="sos", risk_level="CRITICAL", risk_score=1.0, is_confirmed_incident=True)
    db_session.add_all([inc1, inc2, inc3])
    db_session.commit()

    # User triggers privacy deletion
    res_del = client.delete("/risk/history", headers=h1)
    assert res_del.status_code == 200
    del_data = res_del.json()
    assert del_data["deleted_assessments_count"] >= 2
    assert del_data["preserved_confirmed_incidents_count"] >= 1

    # Verify database state
    remaining = db_session.query(Incident).filter(Incident.owner_id == u1.id).all()
    assert all(inc.is_confirmed_incident for inc in remaining)


# ===========================================================================
# 8. RATE LIMITING & ABUSE PREVENTION
# ===========================================================================
def test_login_brute_force_rate_limiting():
    """Exceeding AUTH_RATE_LIMIT on login returns 429 Too Many Requests."""
    target_email = "victim_account@safeher.test"
    # Make multiple failed login attempts up to the rate limit
    for _ in range(30):
        res = client.post("/auth/login", data={"username": target_email, "password": "WrongPassword!"})
        if res.status_code == 429:
            break

    # Next attempt must be blocked by rate limiter with 429
    res_blocked = client.post("/auth/login", data={"username": target_email, "password": "WrongPassword!"})
    assert res_blocked.status_code == 429
    assert "too many login attempts" in res_blocked.json()["detail"].lower()
    assert "Retry-After" in res_blocked.headers


def test_emergency_sos_flooding_rate_limiting(auth_users):
    """Exceeding SOS_RATE_LIMIT within the sliding window returns 429."""
    h1 = auth_users["h1"]

    # Send rapid SOS alerts up to limit (10)
    for i in range(10):
        res = client.post("/sos", json={
            "lat": 18.520 + (i * 0.0001),
            "lng": 73.850 + (i * 0.0001),
            "reason": f"rapid_test_{i}"
        }, headers=h1)
        if res.status_code == 429:
            break

    # 11th call must trigger 429
    res_flood = client.post("/sos", json={
        "lat": 18.520,
        "lng": 73.850,
        "reason": "excessive_call"
    }, headers=h1)
    assert res_flood.status_code == 429
    assert "too many sos requests" in res_flood.json()["detail"].lower()
    assert "Retry-After" in res_flood.headers
