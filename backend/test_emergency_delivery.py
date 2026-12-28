import uuid
import pytest
from fastapi.testclient import TestClient

from main import app, rate_limiter, SessionLocal, SOSAlert
from notification_service import NotificationService


@pytest.fixture(autouse=True)
def reset_state():
    rate_limiter.reset_for_testing()
    NotificationService.reset_cooldowns_for_testing()
    yield
    rate_limiter.reset_for_testing()
    NotificationService.reset_cooldowns_for_testing()


@pytest.fixture
def client():
    return TestClient(app)


def _register_headers(client, prefix="notify_user", name="Meera Joshi"):
    email = f"{prefix}_{uuid.uuid4().hex[:8]}@example.com"
    pwd = "StrongNotifyPass!123"
    reg = client.post("/auth/register", json={"name": name, "email": email, "password": pwd})
    assert reg.status_code == 200
    token = reg.json()["access_token"]
    return {"Authorization": f"Bearer {token}"}


def test_sos_reports_honest_unverified_status_and_prepared_contacts(client):
    h = _register_headers(client, "honest")
    # Add 2 contacts (one selected, one unselected)
    c1 = client.post("/contacts", json={
        "name": "Mom", "country_code": "+91", "phone": "9876543210",
        "relationship": "Parent", "priority": 1, "is_selected": True,
    }, headers=h)
    c2 = client.post("/contacts", json={
        "name": "Backup Friend", "country_code": "+91", "phone": "9876543211",
        "relationship": "Friend", "priority": 2, "is_selected": False,
    }, headers=h)
    assert c1.status_code == 200 and c2.status_code == 200

    sos = client.post("/sos", json={
        "client_id": f"sos-{uuid.uuid4().hex}",
        "lat": 18.5204,
        "lng": 73.8567,
        "reason": "manual_sos_button",
        "risk_score": 1.0,
    }, headers=h)
    assert sos.status_code == 200
    data = sos.json()
    # In local/test environment without live FCM device tokens or real FCM creds, verified must be False
    assert data["network_delivery_verified"] is False
    assert data["network_delivery_status"] in ("no_devices_registered", "simulated_mock_unverified")
    assert data["network_dispatch_attempts"] == 1
    assert data["google_maps_url"] == "https://www.google.com/maps/search/?api=1&query=18.520400,73.856700"
    assert data["tracking_url"] is not None

    # Only selected contacts are prepared with explicit REQUIRES_USER_ACTION status
    assert len(data["prepared_contacts"]) == 1
    assert data["prepared_contacts"][0]["name"] == "Mom"
    assert data["prepared_contacts"][0]["status"] == "REQUIRES_USER_ACTION"


def test_retry_notification_retries_safely_without_duplicate_after_fcm_accepted(client, monkeypatch):
    h1 = _register_headers(client, "retry_owner")
    h2 = _register_headers(client, "retry_other")

    call_count = {"n": 0}

    def fake_send_fail(cls, db, user, alert, tracking_url=None, google_maps_url=None):
        call_count["n"] += 1
        return {"success_count": 0, "failure_count": 1, "status": "failed", "error": "Transient FCM outage"}

    monkeypatch.setattr(NotificationService, "send_emergency_sos_broadcast", classmethod(fake_send_fail))

    sos_cid = f"sos-retry-{uuid.uuid4().hex}"
    sos = client.post("/sos", json={
        "client_id": sos_cid,
        "lat": 18.525,
        "lng": 73.855,
        "reason": "manual_sos_button",
        "risk_score": 1.0,
    }, headers=h1)
    assert sos.status_code == 200
    alert_id = sos.json()["id"]
    assert sos.json()["network_delivery_status"] == "failed"
    assert sos.json()["network_delivery_verified"] is False
    assert call_count["n"] == 1

    # Re-posting same client_id does NOT trigger duplicate dispatch or duplicate DB row
    dup_sos = client.post("/sos", json={
        "client_id": sos_cid,
        "lat": 18.525,
        "lng": 73.855,
        "reason": "manual_sos_button",
        "risk_score": 1.0,
    }, headers=h1)
    assert dup_sos.status_code == 200
    assert dup_sos.json()["id"] == alert_id
    assert call_count["n"] == 1

    # Cross-user access to delivery status or retry is denied
    assert client.get(f"/sos/{alert_id}/delivery-status", headers=h2).status_code == 404
    assert client.post(f"/sos/{alert_id}/retry-notification", headers=h2).status_code == 404

    # Retry succeeds when push transport recovers
    def fake_send_ok(cls, db, user, alert, tracking_url=None, google_maps_url=None):
        call_count["n"] += 1
        return {"success_count": 1, "failure_count": 0, "status": "sent"}

    monkeypatch.setattr(NotificationService, "send_emergency_sos_broadcast", classmethod(fake_send_ok))
    retry1 = client.post(f"/sos/{alert_id}/retry-notification", headers=h1)
    assert retry1.status_code == 200
    r1 = retry1.json()
    assert r1["retried"] is True
    assert r1["already_dispatched"] is False
    assert r1["network_delivery_status"] == "fcm_accepted"
    assert r1["network_delivery_verified"] is True
    assert r1["network_dispatch_attempts"] == 2
    assert call_count["n"] == 2

    # Second retry after already_dispatched does NOT send duplicate FCM broadcast
    retry2 = client.post(f"/sos/{alert_id}/retry-notification", headers=h1)
    assert retry2.status_code == 200
    r2 = retry2.json()
    assert r2["retried"] is False
    assert r2["already_dispatched"] is True
    assert call_count["n"] == 2

    # Delivery status endpoint reflects verified attempt
    status_res = client.get(f"/sos/{alert_id}/delivery-status", headers=h1)
    assert status_res.status_code == 200
    assert status_res.json()["network_delivery_status"] == "fcm_accepted"
    assert status_res.json()["network_delivery_verified"] is True
