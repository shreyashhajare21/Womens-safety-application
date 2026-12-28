from datetime import datetime, timedelta
import uuid
import pytest
from fastapi.testclient import TestClient

from main import (
    app,
    SessionLocal,
    EmergencyLocationSession,
    TRACK_RATE_LIMIT,
    rate_limiter,
    build_google_maps_url,
)


@pytest.fixture(autouse=True)
def reset_limiter():
    rate_limiter.reset_for_testing()
    yield
    rate_limiter.reset_for_testing()


@pytest.fixture
def client():
    return TestClient(app)


def _register_headers(client, prefix="share_user", name="Asha Rao"):
    email = f"{prefix}_{uuid.uuid4().hex[:8]}@example.com"
    pwd = "StrongSharePass!123"
    reg = client.post("/auth/register", json={
        "name": name,
        "email": email,
        "password": pwd,
    })
    assert reg.status_code == 200
    token = reg.json()["access_token"]
    me = client.get("/auth/me", headers={"Authorization": f"Bearer {token}"}).json()
    return {"Authorization": f"Bearer {token}"}, me


def test_google_maps_url_builder():
    assert build_google_maps_url(18.520412, 73.856743) == (
        "https://www.google.com/maps/search/?api=1&query=18.520412,73.856743"
    )
    assert build_google_maps_url(0.0, 0.0) is None
    assert build_google_maps_url(None, 73.8) is None


def test_location_sharing_session_and_public_webpage_privacy(client):
    h, me = _register_headers(client, "track_ok", name="Priya Sharma")

    start_res = client.post("/location/share/start", json={
        "duration_minutes": 30,
        "update_interval_seconds": 10,
        "reason": "manual_live_share",
        "lat": 18.5204,
        "lng": 73.8567,
        "accuracy_m": 12.5,
        "speed_mps": 1.4,
    }, headers=h)
    assert start_res.status_code == 200
    data = start_res.json()
    token = data["tracking_token"]
    assert token and len(token) >= 32
    assert data["status"] == "active"
    assert data["google_maps_url"] == "https://www.google.com/maps/search/?api=1&query=18.520400,73.856700"
    assert f"/track/{token}" in data["tracking_url"]

    # Update location via sharing endpoint
    upd = client.post("/location/share/update", json={
        "session_public_id": data["session_public_id"],
        "lat": 18.5215,
        "lng": 73.8580,
        "accuracy_m": 8.0,
        "speed_mps": 2.1,
    }, headers=h)
    assert upd.status_code == 200
    assert upd.json()["accepted"] is True
    assert upd.json()["session_active"] is True

    # Public JSON endpoint must work without auth and MUST NOT expose private IDs/email
    pub_json = client.get(f"/track/{token}/data")
    assert pub_json.status_code == 200
    body_text = pub_json.text
    pub_data = pub_json.json()
    assert pub_data["display_name"] == "Priya"
    assert pub_data["lat"] == pytest.approx(18.5215, abs=1e-5)
    assert pub_data["lng"] == pytest.approx(73.8580, abs=1e-5)
    assert pub_data["accuracy_m"] == pytest.approx(8.0, abs=0.1)
    assert pub_data["google_maps_url"] == "https://www.google.com/maps/search/?api=1&query=18.521500,73.858000"
    assert len(pub_data["recent_trail"]) == 2
    assert "owner_id" not in pub_data
    assert "user_id" not in pub_data
    assert me["email"] not in body_text

    # Public lightweight HTML page renders properly and sets privacy headers
    pub_html = client.get(f"/track/{token}")
    assert pub_html.status_code == 200
    assert "text/html" in pub_html.headers["content-type"]
    assert pub_html.headers.get("referrer-policy") == "no-referrer"
    assert "Open in Google Maps" in pub_html.text
    assert "Priya" in pub_html.text
    assert me["email"] not in pub_html.text


def test_tracking_link_authorization_revocation_and_cross_user_isolation(client):
    h1, _ = _register_headers(client, "owner")
    h2, _ = _register_headers(client, "other")

    # Invalid / unguessable check
    assert client.get("/track/too-short").status_code == 404
    assert client.get("/track/" + ("x" * 40) + "/data").status_code == 404

    start_res = client.post("/location/share/start", json={
        "lat": 18.5300,
        "lng": 73.8400,
        "accuracy_m": 10.0,
    }, headers=h1).json()
    token = start_res["tracking_token"]
    pub_id = start_res["session_public_id"]

    # Another user cannot revoke or stop the owner's sharing session
    assert client.post(f"/location/share/{pub_id}/revoke", headers=h2).status_code == 404
    assert client.post("/location/share/stop", json={"session_public_id": pub_id}, headers=h2).status_code == 404

    # Owner revokes the tracking link
    rev = client.post(f"/location/share/{pub_id}/revoke", headers=h1)
    assert rev.status_code == 200
    assert rev.json()["status"] == "revoked"

    # Tracking webpage and data are immediately blocked with 403
    assert client.get(f"/track/{token}/data").status_code == 403
    assert client.get(f"/track/{token}").status_code == 403

    # Subsequent location updates are rejected as inactive
    upd = client.post("/location/share/update", json={
        "session_public_id": pub_id,
        "lat": 18.531,
        "lng": 73.841,
        "accuracy_m": 10.0,
    }, headers=h1)
    assert upd.status_code == 200
    assert upd.json()["accepted"] is False
    assert upd.json()["session_active"] is False
    assert upd.json()["status"] == "revoked"


def test_tracking_link_expiration_stops_access_and_updates(client):
    h, _ = _register_headers(client, "expiry")
    start_res = client.post("/location/share/start", json={
        "duration_minutes": 10,
        "lat": 18.5100,
        "lng": 73.8500,
        "accuracy_m": 15.0,
    }, headers=h).json()
    token = start_res["tracking_token"]
    pub_id = start_res["session_public_id"]

    # Force expiration in DB
    db = SessionLocal()
    try:
        sess = db.query(EmergencyLocationSession).filter(EmergencyLocationSession.public_id == pub_id).first()
        assert sess is not None
        sess.expires_at = datetime.utcnow() - timedelta(minutes=1)
        db.commit()
    finally:
        db.close()

    assert client.get(f"/track/{token}/data").status_code == 410
    assert client.get(f"/track/{token}").status_code == 410

    upd = client.post("/location/share/update", json={
        "session_public_id": pub_id,
        "lat": 18.511,
        "lng": 73.851,
        "accuracy_m": 12.0,
    }, headers=h).json()
    assert upd["accepted"] is False
    assert upd["session_active"] is False
    assert upd["status"] == "expired"


def test_sos_auto_starts_and_resolution_stops_sharing(client):
    h, _ = _register_headers(client, "sos_auto")
    sos = client.post("/sos", json={
        "lat": 18.525,
        "lng": 73.855,
        "reason": "manual_sos_button",
        "risk_score": 1.0,
    }, headers=h)
    assert sos.status_code == 200
    sos_data = sos.json()
    assert sos_data["tracking_session_id"] is not None
    assert sos_data["tracking_url"] is not None
    assert sos_data["google_maps_url"] == "https://www.google.com/maps/search/?api=1&query=18.525000,73.855000"

    token = sos_data["tracking_url"].split("/track/")[-1]
    assert client.get(f"/track/{token}/data").status_code == 200

    # Resolving the SOS automatically terminates live sharing
    res = client.post(f"/sos/{sos_data['id']}/resolve", headers=h)
    assert res.status_code == 200
    assert res.json()["stopped_sharing_sessions"] >= 1
    assert client.get(f"/track/{token}/data").status_code == 410

    active = client.get("/location/share/active", headers=h).json()
    assert active["active"] is False


def test_tracking_link_rate_limiting_and_inaccurate_fix_filtering(client):
    h, _ = _register_headers(client, "ratelimit")
    start_res = client.post("/location/share/start", json={
        "lat": 18.5400,
        "lng": 73.8600,
        "accuracy_m": 10.0,
    }, headers=h).json()
    token = start_res["tracking_token"]
    pub_id = start_res["session_public_id"]

    # Poor GPS accuracy (>150m) must not overwrite valid live fix
    bad_acc = client.post("/location/share/update", json={
        "session_public_id": pub_id,
        "lat": 18.9999,
        "lng": 73.9999,
        "accuracy_m": 450.0,
    }, headers=h).json()
    assert bad_acc["accepted"] is False
    assert "poor accuracy" in (bad_acc["warning"] or "").lower()

    # Zero / null-island GPS coordinates must be rejected
    bad_coords = client.post("/location/share/update", json={
        "session_public_id": pub_id,
        "lat": 0.0,
        "lng": 0.0,
        "accuracy_m": 5.0,
    }, headers=h)
    assert bad_coords.status_code == 422

    # Rate limit enforcement
    rate_limiter.reset_for_testing()
    statuses = [client.get(f"/track/{token}/data").status_code for _ in range(TRACK_RATE_LIMIT + 1)]
    assert statuses[:-1] == [200] * TRACK_RATE_LIMIT
    assert statuses[-1] == 429


def test_offline_location_batch_sync_updates_active_sharing_session(client):
    h, _ = _register_headers(client, "offline_sync")
    start_res = client.post("/location/share/start", json={
        "lat": 18.5200,
        "lng": 73.8500,
        "accuracy_m": 14.0,
    }, headers=h).json()
    pub_id = start_res["session_public_id"]
    token = start_res["tracking_token"]

    queued_cid = f"loc-{uuid.uuid4().hex}"
    later_ts = (datetime.utcnow() + timedelta(seconds=20)).isoformat()
    sync_res = client.post("/sync/batch", json={
        "locations": [
            {
                "client_id": queued_cid,
                "lat": 18.5290,
                "lng": 73.8590,
                "accuracy_m": 9.5,
                "speed_mps": 3.0,
                "was_offline": True,
                "timestamp": later_ts,
                "sharing_session_id": pub_id,
            }
        ],
        "sos_events": [],
    }, headers=h)
    assert sync_res.status_code == 200
    assert sync_res.json()["synced_locations"] == 1

    pub_data = client.get(f"/track/{token}/data").json()
    assert pub_data["lat"] == pytest.approx(18.5290, abs=1e-5)
    assert pub_data["lng"] == pytest.approx(73.8590, abs=1e-5)

    # Duplicate client_id retry & older out-of-order offline point must not overwrite newer coordinate
    older_ts = (datetime.utcnow() - timedelta(minutes=5)).isoformat()
    retry_res = client.post("/sync/batch", json={
        "locations": [
            {
                "client_id": queued_cid,
                "lat": 18.1111,
                "lng": 73.1111,
                "accuracy_m": 10.0,
                "was_offline": True,
                "timestamp": later_ts,
                "sharing_session_id": pub_id,
            },
            {
                "client_id": f"loc-{uuid.uuid4().hex}",
                "lat": 18.5000,
                "lng": 73.8000,
                "accuracy_m": 10.0,
                "was_offline": True,
                "timestamp": older_ts,
                "sharing_session_id": pub_id,
            },
        ],
        "sos_events": [],
    }, headers=h)
    assert retry_res.status_code == 200
    assert retry_res.json()["synced_locations"] == 1
    pub_after = client.get(f"/track/{token}/data").json()
    assert pub_after["lat"] == pytest.approx(18.5290, abs=1e-5)


def test_sos_without_gps_coordinates_handles_gracefully(client):
    h, _ = _register_headers(client, "no_gps_sos")
    sos = client.post("/sos", json={
        "lat": None,
        "lng": None,
        "reason": "voice_distress",
        "risk_score": 0.95,
    }, headers=h)
    assert sos.status_code == 200
    body = sos.json()
    assert body["tracking_session_id"] is not None
    assert body["google_maps_url"] is None
    token = body["tracking_url"].split("/track/")[-1]
    pub = client.get(f"/track/{token}/data")
    assert pub.status_code == 200
    assert pub.json()["lat"] is None
    assert pub.json()["lng"] is None

