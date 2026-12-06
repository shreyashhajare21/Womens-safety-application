import pytest
import json
import uuid
from fastapi.testclient import TestClient
from main import app, get_db, Base, engine, User, SOSAlert, Incident
from sqlalchemy.orm import sessionmaker

TestingSessionLocal = sessionmaker(autocommit=False, autoflush=False, bind=engine)

@pytest.fixture
def client():
    return TestClient(app)

@pytest.fixture
def auth_headers(client):
    email = f"wearable_user_{uuid.uuid4().hex[:8]}@example.com"
    pwd = "WearableTestPass!123"
    client.post("/auth/register", json={
        "email": email,
        "password": pwd,
        "name": "Wearable Test User",
        "phone": "+919876543210"
    })
    res = client.post("/auth/login", data={"username": email, "password": pwd})
    token = res.json()["access_token"]
    return {"Authorization": f"Bearer {token}"}

def test_wearable_sos_trigger_with_device_metadata(client, auth_headers):
    """Verifies backend accepts wearable SOS triggers, stores delivered_via and device_metadata."""
    client_uuid = str(uuid.uuid4())
    device_info = {
        "device_type": "BLE_PANIC_BUTTON",
        "device_id": "F4:B8:5E:21:9A:01",
        "battery_pct": 92,
        "trigger_detail": "BUTTON_DOUBLE_PRESS"
    }

    res = client.post("/sos", json={
        "client_id": client_uuid,
        "lat": 18.5204,
        "lng": 73.8567,
        "reason": "wearable_panic_button",
        "risk_score": 1.0,
        "delivered_via": "wearable_ble",
        "device_metadata": device_info
    }, headers=auth_headers)

    assert res.status_code == 200
    data = res.json()
    assert data["client_id"] == client_uuid
    assert data["status"] == "confirmed"
    assert data["delivered_via"] == "wearable_ble"

    # Verify incident record factors_json contains device_metadata
    db = TestingSessionLocal()
    try:
        inc = db.query(Incident).filter(Incident.factors_json.contains(client_uuid)).first()
        assert inc is not None
        factors = json.loads(inc.factors_json)
        assert factors["reason"] == "wearable_panic_button"
        assert factors["delivered_via"] == "wearable_ble"
        assert factors["device_metadata"]["device_type"] == "BLE_PANIC_BUTTON"
        assert factors["device_metadata"]["battery_pct"] == 92
    finally:
        db.close()

def test_wearable_sos_duplicate_suppression_by_client_id(client, auth_headers):
    """Verifies that link retries sending the same client_id do not create duplicate SOS alerts."""
    client_uuid = str(uuid.uuid4())
    payload = {
        "client_id": client_uuid,
        "lat": 18.5204,
        "lng": 73.8567,
        "reason": "wearable_double_click",
        "risk_score": 1.0,
        "delivered_via": "wearable_wearos"
    }

    # First trigger
    res1 = client.post("/sos", json=payload, headers=auth_headers)
    assert res1.status_code == 200
    alert_id_1 = res1.json()["id"]

    # Duplicate link-retry trigger with exact same client_id
    res2 = client.post("/sos", json=payload, headers=auth_headers)
    assert res2.status_code == 200
    alert_id_2 = res2.json()["id"]

    assert alert_id_1 == alert_id_2, "Duplicate client_id must return existing SOS alert without duplicate creation"

    # Confirm only one alert exists in database for this client_id
    db = TestingSessionLocal()
    try:
        count = db.query(SOSAlert).filter(SOSAlert.client_id == client_uuid).count()
        assert count == 1
    finally:
        db.close()

def test_wearable_sos_cancellation_during_grace_period(client, auth_headers):
    """Verifies an armed wearable SOS alert can be cancelled during the grace period."""
    client_uuid = str(uuid.uuid4())
    arm_res = client.post("/sos/arm", json={
        "client_id": client_uuid,
        "lat": 18.5204,
        "lng": 73.8567,
        "reason": "wearable_sos_crown_gesture",
        "delivered_via": "wearable_wearos"
    }, headers=auth_headers)

    assert arm_res.status_code == 200
    alert_id = arm_res.json()["id"]
    assert arm_res.json()["status"] == "armed"

    cancel_res = client.post("/sos/cancel", json={"alert_id": alert_id}, headers=auth_headers)
    assert cancel_res.status_code == 200
    assert cancel_res.json()["cancelled"] == alert_id

    # Verify status in database
    db = TestingSessionLocal()
    try:
        alert = db.query(SOSAlert).filter(SOSAlert.id == alert_id).first()
        assert alert.status == "cancelled"
    finally:
        db.close()

def test_phone_only_workflow_unaffected(client, auth_headers):
    """Verifies standard phone-only manual SOS and risk assessment work identically without wearable signals."""
    assess_res = client.post("/risk/assess", json={
        "lat": 18.5204,
        "lng": 73.8567,
        "stationary_seconds": 5.0
    }, headers=auth_headers)
    assert assess_res.status_code == 200
    assert "risk_score" in assess_res.json()

    manual_sos_res = client.post("/sos", json={
        "lat": 18.5204,
        "lng": 73.8567,
        "reason": "phone_screen_button",
        "delivered_via": "network"
    }, headers=auth_headers)
    assert manual_sos_res.status_code == 200
    assert manual_sos_res.json()["status"] == "confirmed"

