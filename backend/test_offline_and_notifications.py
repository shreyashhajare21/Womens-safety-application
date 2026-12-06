import pytest
import uuid
from fastapi.testclient import TestClient
from main import app, SessionLocal, User, RiskZone, DeviceToken, LocationPing, SOSAlert, Incident, pwd_context, create_access_token

client = TestClient(app)

@pytest.fixture(scope="module")
def test_user_and_token():
    db = SessionLocal()
    unique_email = f"testuser_{uuid.uuid4().hex[:6]}@safeher.test"
    user = User(
        name="Test Protected User",
        email=unique_email,
        hashed_password=pwd_context.hash("password123")
    )
    db.add(user)
    db.commit()
    db.refresh(user)
    token = create_access_token({"sub": user.email})
    headers = {"Authorization": f"Bearer {token}"}
    yield user, headers
    db.close()

def test_risk_zones_endpoint():
    resp = client.get("/riskzones")
    assert resp.status_code == 200
    zones = resp.json()
    assert isinstance(zones, list)
    assert len(zones) >= 2
    assert "lat" in zones[0] and "lng" in zones[0] and "radius_m" in zones[0]

def test_device_token_lifecycle(test_user_and_token):
    _, headers = test_user_and_token
    token_str = f"fcm_token_{uuid.uuid4().hex}"

    # 1. Register device token
    reg_resp = client.post("/api/notifications/device-token", json={"token": token_str, "platform": "android"}, headers=headers)
    assert reg_resp.status_code == 200
    assert reg_resp.json()["token"] == token_str

    # 2. List device tokens
    list_resp = client.get("/api/notifications/device-tokens", headers=headers)
    assert list_resp.status_code == 200
    tokens = [t["token"] for t in list_resp.json()]
    assert token_str in tokens

    # 3. Unregister device token
    del_resp = client.request("DELETE", "/api/notifications/device-token", json={"token": token_str, "platform": "android"}, headers=headers)
    assert del_resp.status_code == 200
    assert del_resp.json()["deleted"] is True

def test_sos_idempotency_with_client_id(test_user_and_token):
    user, headers = test_user_and_token
    client_id = f"client_sos_{uuid.uuid4().hex}"

    payload = {
        "client_id": client_id,
        "lat": 18.5204,
        "lng": 73.8567,
        "reason": "MANUAL_SOS",
        "risk_score": 1.0,
        "delivered_via": "network"
    }

    # First call creates alert
    resp1 = client.post("/sos", json=payload, headers=headers)
    assert resp1.status_code == 200
    data1 = resp1.json()
    alert_id_1 = data1["id"]

    # Second call with same client_id returns existing alert (idempotent)
    resp2 = client.post("/sos", json=payload, headers=headers)
    assert resp2.status_code == 200
    data2 = resp2.json()
    assert data2["id"] == alert_id_1
    assert data2["client_id"] == client_id

def test_batch_sync_idempotency(test_user_and_token):
    _, headers = test_user_and_token
    loc_client_id = f"loc_{uuid.uuid4().hex}"
    sos_client_id = f"sos_{uuid.uuid4().hex}"

    batch_payload = {
        "locations": [
            {"client_id": loc_client_id, "lat": 18.520, "lng": 73.856, "speed_mps": 1.5, "was_offline": True}
        ],
        "sos_events": [
            {"client_id": sos_client_id, "lat": 18.520, "lng": 73.856, "reason": "offline_trigger", "risk_score": 0.9}
        ]
    }

    # First sync inserts
    resp1 = client.post("/sync/batch", json=batch_payload, headers=headers)
    assert resp1.status_code == 200
    assert resp1.json()["synced_locations"] == 1
    assert resp1.json()["synced_sos"] == 1

    # Second sync with same client_ids skips duplicates
    resp2 = client.post("/sync/batch", json=batch_payload, headers=headers)
    assert resp2.status_code == 200
    assert resp2.json()["synced_locations"] == 0
    assert resp2.json()["synced_sos"] == 0

def test_comprehensive_sync_full_flow(test_user_and_token):
    _, headers = test_user_and_token
    journey_id = f"journey_{uuid.uuid4().hex}"
    loc_id = f"loc_{uuid.uuid4().hex}"
    event_id = f"event_{uuid.uuid4().hex}"
    assess_id = f"assess_{uuid.uuid4().hex}"
    alert_id = f"alert_{uuid.uuid4().hex}"
    behav_id = f"behav_{uuid.uuid4().hex}"

    comprehensive_payload = {
        "journeys": [
            {
                "client_id": journey_id,
                "origin_lat": 18.520,
                "origin_lng": 73.856,
                "dest_lat": 18.530,
                "dest_lng": 73.866,
                "status": "completed",
                "max_deviation_m": 300.0
            }
        ],
        "locations": [
            {
                "client_id": loc_id,
                "journey_client_id": journey_id,
                "lat": 18.525,
                "lng": 73.860,
                "speed_mps": 2.0,
                "was_offline": True
            }
        ],
        "risk_events": [
            {
                "client_id": event_id,
                "journey_client_id": journey_id,
                "risk_score": 0.75,
                "risk_level": "HIGH_RISK",
                "event_type": "route_deviation",
                "lat": 18.525,
                "lng": 73.860
            }
        ],
        "risk_assessments": [
            {
                "client_id": assess_id,
                "lat": 18.525,
                "lng": 73.860,
                "hour": 23,
                "risk_score": 0.85,
                "risk_level": "CRITICAL",
                "factors_json": "{\"time_of_day\": 0.85}"
            }
        ],
        "emergency_alerts": [
            {
                "client_id": alert_id,
                "lat": 18.525,
                "lng": 73.860,
                "trigger_type": "OFFLINE_MANUAL_SOS",
                "risk_score": 1.0
            }
        ],
        "behavior_observations": [
            {
                "client_id": behav_id,
                "lat": 18.525,
                "lng": 73.860,
                "hour_of_day": 14,
                "day_of_week": 2,
                "dwell_minutes": 15.0,
                "is_anomaly": False
            }
        ]
    }

    resp1 = client.post("/sync/comprehensive", json=comprehensive_payload, headers=headers)
    assert resp1.status_code == 200
    res1 = resp1.json()
    assert res1["synced_journeys"] == 1
    assert res1["synced_locations"] == 1
    assert res1["synced_risk_events"] == 1
    assert res1["synced_assessments"] == 1
    assert res1["synced_emergency_alerts"] == 1

    # Repeating the sync must be completely idempotent (0 new items added)
    resp2 = client.post("/sync/comprehensive", json=comprehensive_payload, headers=headers)
    assert resp2.status_code == 200
    res2 = resp2.json()
    assert res2["synced_journeys"] == 0
    assert res2["synced_locations"] == 0
    assert res2["synced_risk_events"] == 0
    assert res2["synced_assessments"] == 0
    assert res2["synced_emergency_alerts"] == 0
