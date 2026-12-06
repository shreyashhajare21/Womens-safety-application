import uuid
import pytest
from datetime import datetime, timedelta
from jose import jwt
from fastapi.testclient import TestClient

from main import (
    app, SessionLocal, User, Contact, Journey, SOSAlert, LocationPing,
    pwd_context, create_access_token, SECRET_KEY, ALGORITHM
)
from notification_service import NotificationService

client = TestClient(app)

@pytest.fixture
def db_session():
    db = SessionLocal()
    yield db
    db.close()

@pytest.fixture
def two_users(db_session):
    u1_email = f"audit_user1_{uuid.uuid4().hex[:6]}@safeher.test"
    u2_email = f"audit_user2_{uuid.uuid4().hex[:6]}@safeher.test"
    user1 = User(name="Audit User One", email=u1_email, hashed_password=pwd_context.hash("pass123"))
    user2 = User(name="Audit User Two", email=u2_email, hashed_password=pwd_context.hash("pass456"))
    db_session.add_all([user1, user2])
    db_session.commit()
    db_session.refresh(user1)
    db_session.refresh(user2)

    token1 = create_access_token({"sub": user1.email})
    token2 = create_access_token({"sub": user2.email})
    headers1 = {"Authorization": f"Bearer {token1}"}
    headers2 = {"Authorization": f"Bearer {token2}"}

    return (user1, headers1), (user2, headers2)


# ===========================================================================
# 1. AUTHENTICATION & AUTHORIZATION TESTS
# ===========================================================================
def test_user_registration_success():
    email = f"reg_{uuid.uuid4().hex[:6]}@safeher.test"
    res = client.post("/auth/register", json={"name": "New User", "email": email, "password": "securepassword"})
    assert res.status_code == 200
    assert "access_token" in res.json()
    assert res.json()["token_type"] == "bearer"

def test_user_registration_duplicate_email():
    email = f"reg_dup_{uuid.uuid4().hex[:6]}@safeher.test"
    res1 = client.post("/auth/register", json={"name": "Dup 1", "email": email, "password": "Password123!"})
    assert res1.status_code == 200
    res2 = client.post("/auth/register", json={"name": "Dup 2", "email": email, "password": "Password123!"})
    assert res2.status_code == 400
    assert "already registered" in res2.json()["detail"].lower()

def test_login_success_and_failure(two_users):
    (user1, _), _ = two_users
    # Valid login
    res = client.post("/auth/login", data={"username": user1.email, "password": "pass123"})
    assert res.status_code == 200
    assert "access_token" in res.json()

    # Invalid password
    res_bad = client.post("/auth/login", data={"username": user1.email, "password": "wrong_password"})
    assert res_bad.status_code == 401

    # Non-existent email
    res_no = client.post("/auth/login", data={"username": "nobody@nowhere.com", "password": "any"})
    assert res_no.status_code == 401

def test_token_validation_and_expiration():
    # Invalid token format
    res_invalid = client.get("/auth/me", headers={"Authorization": "Bearer invalid.token.payload"})
    assert res_invalid.status_code == 401

    # Expired token
    expired_payload = {
        "sub": "expired@test.com",
        "exp": datetime.utcnow() - timedelta(minutes=10)
    }
    expired_token = jwt.encode(expired_payload, SECRET_KEY, algorithm=ALGORITHM)
    res_expired = client.get("/auth/me", headers={"Authorization": f"Bearer {expired_token}"})
    assert res_expired.status_code == 401

def test_user_profile_access(two_users):
    (user1, h1), (user2, h2) = two_users
    res1 = client.get("/auth/me", headers=h1)
    assert res1.status_code == 200
    assert res1.json()["email"] == user1.email
    assert res1.json()["id"] == user1.id

    res2 = client.get("/users/me", headers=h2)
    assert res2.status_code == 200
    assert res2.json()["email"] == user2.email


# ===========================================================================
# 2. EMERGENCY CONTACTS & DATA ISOLATION TESTS
# ===========================================================================
def test_emergency_contact_crud_and_ownership(two_users):
    (user1, h1), (user2, h2) = two_users

    # User 1 creates contact
    create_res = client.post("/contacts", json={"name": "Mom", "phone": "+919876543210"}, headers=h1)
    assert create_res.status_code == 200
    contact_id = create_res.json()["id"]

    # User 1 lists contacts -> sees Mom
    list1 = client.get("/contacts", headers=h1).json()
    assert any(c["id"] == contact_id for c in list1)

    # User 2 lists contacts -> DOES NOT see User 1's contact
    list2 = client.get("/contacts", headers=h2).json()
    assert not any(c["id"] == contact_id for c in list2)

    # User 2 tries to update User 1's contact -> 404 forbidden/not found
    update_res = client.put(f"/contacts/{contact_id}", json={"name": "Hacked", "phone": "000"}, headers=h2)
    assert update_res.status_code == 404

    # User 1 updates contact -> succeeds
    update_ok = client.put(f"/contacts/{contact_id}", json={"name": "Mother", "phone": "+919876543211"}, headers=h1)
    assert update_ok.status_code == 200
    assert update_ok.json()["name"] == "Mother"

    # User 2 tries to delete User 1's contact -> 404
    del_bad = client.delete(f"/contacts/{contact_id}", headers=h2)
    assert del_bad.status_code == 404

    # User 1 deletes contact -> succeeds
    del_ok = client.delete(f"/contacts/{contact_id}", headers=h1)
    assert del_ok.status_code == 200


# ===========================================================================
# 3. LOCATION & COORDINATE VALIDATION TESTS
# ===========================================================================
def test_location_ping_and_history(two_users):
    (user1, h1), (user2, h2) = two_users

    # Submit location ping
    ping_res = client.post(
        "/location/ping",
        json={"lat": 18.5204, "lng": 73.8567, "speed_mps": 1.4, "was_offline": False},
        headers=h1
    )
    assert ping_res.status_code == 200
    assert ping_res.json()["received"] is True

    # Retrieve latest location
    latest = client.get("/location/latest", headers=h1)
    assert latest.status_code == 200
    assert abs(latest.json()["lat"] - 18.5204) < 1e-4

    # Check location history
    hist = client.get("/location/history", headers=h1)
    assert hist.status_code == 200
    assert len(hist.json()) >= 1
    assert abs(hist.json()[0]["lat"] - 18.5204) < 1e-4

    # User 2 cannot see User 1's latest location via /location/latest
    # (User 2 has no recorded location yet)
    u2_latest = client.get("/location/latest", headers=h2)
    assert u2_latest.status_code == 404

def test_coordinate_validation_bounds(two_users):
    _, h1 = two_users[0]
    # Invalid lat > 90
    bad_lat = client.post("/location/ping", json={"lat": 95.0, "lng": 73.8567}, headers=h1)
    assert bad_lat.status_code == 422

    # Invalid lng > 180
    bad_lng = client.post("/location/ping", json={"lat": 18.5204, "lng": 185.0}, headers=h1)
    assert bad_lng.status_code == 422

    # Invalid lat < -90 in journey start
    bad_journey = client.post(
        "/journey/start",
        json={"origin_lat": -95.0, "origin_lng": 73.0, "dest_lat": 18.0, "dest_lng": 73.0},
        headers=h1
    )
    assert bad_journey.status_code == 422


# ===========================================================================
# 4. RISK ASSESSMENT & ML ANOMALY DETECTION TESTS
# ===========================================================================
def test_risk_assessment_normal_and_elevated(two_users):
    _, h1 = two_users[0]

    # Normal daytime conditions without anomalous movement
    ctx_normal = {
        "lat": 18.5204,
        "lng": 73.8567,
        "hour": 14,
        "stationary_seconds": 0.0,
        "sensor": {"accel_mag": 9.8, "jerk": 1.2, "gyro_mag": 0.8, "step_freq": 1.8}
    }
    res_normal = client.post("/risk/assess", json=ctx_normal, headers=h1)
    assert res_normal.status_code == 200
    data_normal = res_normal.json()
    assert data_normal["risk_level"] in ["NORMAL", "SLIGHTLY_UNUSUAL"]
    assert data_normal["should_escalate"] is False
    assert len(data_normal["factors"]) == 5

    # Simulated severe fall / impact condition (high accel magnitude, high jerk, post-fall stillness)
    ctx_fall = {
        "lat": 18.5204,
        "lng": 73.8567,
        "hour": 23,
        "stationary_seconds": 130.0,
        "sensor": {"accel_mag": 28.5, "jerk": 18.0, "gyro_mag": 9.0, "step_freq": 0.2}
    }
    res_fall = client.post("/risk/assess", json=ctx_fall, headers=h1)
    assert res_fall.status_code == 200
    data_fall = res_fall.json()
    assert data_fall["risk_score"] > 0.50
    assert data_fall["should_escalate"] is True
    assert data_fall["countdown_seconds"] == 15
    assert "Overall Risk" in data_fall["explanation"]

def test_ml_analyze_endpoint():
    # Normal movement
    res_norm = client.post("/ml/analyze", json={"accel_mag": 9.8, "jerk": 1.0, "gyro_mag": 0.5, "step_freq": 1.8})
    assert res_norm.status_code == 200
    assert res_norm.json()["label"] == "normal_activity"
    assert res_norm.json()["is_anomaly"] is False

    # Anomalous impact/fall
    res_anom = client.post("/ml/analyze", json={"accel_mag": 32.0, "jerk": 22.0, "gyro_mag": 10.0, "step_freq": 0.1})
    assert res_anom.status_code == 200
    assert res_anom.json()["risk_score"] > 0.6


# ===========================================================================
# 5. JOURNEY LIFECYCLE & OWNERSHIP TESTS
# ===========================================================================
def test_journey_lifecycle_and_ownership(two_users):
    (user1, h1), (user2, h2) = two_users

    # User 1 starts journey
    payload = {
        "origin_lat": 18.5204, "origin_lng": 73.8567,
        "dest_lat": 18.5304, "dest_lng": 73.8667,
        "max_deviation_m": 250.0
    }
    j_res = client.post("/journey/start", json=payload, headers=h1)
    assert j_res.status_code == 200
    journey_id = j_res.json()["id"]
    assert j_res.json()["status"] == "active"

    # Active journey check
    active = client.get("/journey/active", headers=h1)
    assert active.status_code == 200
    assert active.json()["id"] == journey_id

    # User 2 cannot see User 1's active journey
    active2 = client.get("/journey/active", headers=h2)
    assert active2.status_code == 200
    assert active2.json() is None

    # User 2 tries to ping User 1's journey -> 404
    bad_ping = client.post("/journey/ping", json={"journey_id": journey_id, "lat": 18.525, "lng": 73.860}, headers=h2)
    assert bad_ping.status_code == 404

    # User 1 pings journey
    good_ping = client.post("/journey/ping", json={"journey_id": journey_id, "lat": 18.525, "lng": 73.860}, headers=h1)
    assert good_ping.status_code == 200

    # User 2 tries to end User 1's journey -> 404
    bad_end = client.post(f"/journey/{journey_id}/end", headers=h2)
    assert bad_end.status_code == 404

    # User 1 ends journey
    good_end = client.post(f"/journey/{journey_id}/end", headers=h1)
    assert good_end.status_code == 200
    assert good_end.json()["status"] == "cancelled"


# ===========================================================================
# 6. SOS LIFECYCLE & COUNTDOWN CANCELLATION TESTS
# ===========================================================================
def test_sos_arm_cancel_and_immediate_lifecycle(two_users):
    (user1, h1), (user2, h2) = two_users

    # Arm SOS (initiates countdown)
    arm_res = client.post("/sos/arm", json={"lat": 18.5204, "lng": 73.8567, "reason": "potential_threat"}, headers=h1)
    assert arm_res.status_code == 200
    alert_id = arm_res.json()["id"]
    assert arm_res.json()["status"] == "armed"

    # User 2 cannot cancel User 1's SOS
    cancel_bad = client.post("/sos/cancel", json={"alert_id": alert_id}, headers=h2)
    assert cancel_bad.status_code == 404

    # User 1 cancels SOS (false alarm successfully aborted)
    cancel_ok = client.post("/sos/cancel", json={"alert_id": alert_id}, headers=h1)
    assert cancel_ok.status_code == 200
    assert cancel_ok.json()["cancelled"] == alert_id

    # Immediate confirmed SOS
    sos_res = client.post("/sos", json={"lat": 18.5204, "lng": 73.8567, "reason": "MANUAL_SOS"}, headers=h1)
    assert sos_res.status_code == 200
    assert sos_res.json()["status"] == "confirmed"

    # SOS History
    history = client.get("/sos/history", headers=h1)
    assert history.status_code == 200
    assert len(history.json()) >= 2


# ===========================================================================
# 7. NOTIFICATION SYSTEM AUDIT & SIMULATION FALLBACK
# ===========================================================================
def test_notification_service_mock_mode(db_session, two_users):
    (user1, _), _ = two_users

    # Verify NotificationService gracefully simulates when FCM credentials are absent
    assert NotificationService.is_fcm_live() is False

    res = NotificationService.send_multicast(
        tokens=["simulated_device_token_xyz"],
        title="Test Alert",
        body="This is an audit test message",
        data={"audit": "phase1"}
    )
    assert res["status"] == "simulated_success"
    assert res["success_count"] == 1
    assert res["failure_count"] == 0

    # User with no devices registered
    empty_res = NotificationService.notify_user_devices(db_session, user1.id, "Title", "Body")
    assert empty_res["status"] == "no_devices_registered"
