import uuid
import pytest
from fastapi.testclient import TestClient
from main import app


@pytest.fixture
def client():
    return TestClient(app)


def _register_headers(client, prefix="contact_user"):
    email = f"{prefix}_{uuid.uuid4().hex[:8]}@example.com"
    pwd = "StrongContactPass!123"
    reg = client.post("/auth/register", json={
        "name": "Test User",
        "email": email,
        "password": pwd,
    })
    assert reg.status_code == 200
    token = reg.json()["access_token"]
    return {"Authorization": f"Bearer {token}"}


def test_contact_crud_with_country_code_relationship_and_priority(client):
    h = _register_headers(client, "crud")

    # Add P2 contact first, then P1 contact to verify priority sorting
    r2 = client.post("/contacts", json={
        "name": "Riya Roommate",
        "country_code": "+91",
        "phone": "98765-43211",
        "relationship": "Friend",
        "priority": 2,
        "is_selected": True,
    }, headers=h)
    assert r2.status_code == 200
    d2 = r2.json()
    assert d2["phone_normalized"] == "+919876543211"
    assert d2["relationship"] == "Friend"
    assert d2["priority"] == 2

    r1 = client.post("/contacts", json={
        "name": "Mom",
        "country_code": "+91",
        "phone": "9876543210",
        "relationship": "Parent",
        "priority": 1,
        "is_selected": True,
    }, headers=h)
    assert r1.status_code == 200

    # List should be ordered by priority ascending (P1 Mom before P2 Riya)
    listed = client.get("/contacts", headers=h).json()
    assert [c["name"] for c in listed] == ["Mom", "Riya Roommate"]

    # Edit Riya -> Partner, priority 1, US country code
    upd = client.put(f"/contacts/{d2['id']}", json={
        "name": "Riya Sharma",
        "country_code": "+1",
        "phone": "4155551234",
        "relationship": "Partner",
        "priority": 1,
        "is_selected": False,
    }, headers=h)
    assert upd.status_code == 200
    upd_json = upd.json()
    assert upd_json["phone_normalized"] == "+14155551234"
    assert upd_json["relationship"] == "Partner"
    assert upd_json["is_selected"] is False

    # Delete Mom
    del_res = client.delete(f"/contacts/{r1.json()['id']}", headers=h)
    assert del_res.status_code == 200
    remaining = client.get("/contacts", headers=h).json()
    assert len(remaining) == 1
    assert remaining[0]["id"] == d2["id"]


def test_phone_validation_and_duplicate_prevention(client):
    h = _register_headers(client, "dup")

    # Invalid phone numbers rejected
    bad_cc = client.post("/contacts", json={
        "name": "Invalid CC", "country_code": "91", "phone": "9876543210", "relationship": "Friend", "priority": 1
    }, headers=h)
    assert bad_cc.status_code == 422

    bad_short = client.post("/contacts", json={
        "name": "Too Short", "country_code": "+91", "phone": "12345", "relationship": "Friend", "priority": 1
    }, headers=h)
    assert bad_short.status_code == 422

    bad_zeros = client.post("/contacts", json={
        "name": "Zeros", "country_code": "+91", "phone": "0000000000", "relationship": "Friend", "priority": 1
    }, headers=h)
    assert bad_zeros.status_code == 422

    # Valid add
    ok1 = client.post("/contacts", json={
        "name": "Primary", "country_code": "+91", "phone": "9811122233", "relationship": "Family", "priority": 1
    }, headers=h)
    assert ok1.status_code == 200

    # Duplicate normalized number (even formatted with spaces/hyphens or E.164) must fail with 409
    dup = client.post("/contacts", json={
        "name": "Primary Copy", "country_code": "+91", "phone": "98111-22233", "relationship": "Family", "priority": 2
    }, headers=h)
    assert dup.status_code == 409

    # Create second distinct contact and try updating it to the first contact's number -> 409
    ok2 = client.post("/contacts", json={
        "name": "Secondary", "country_code": "+91", "phone": "9844455566", "relationship": "Friend", "priority": 2
    }, headers=h)
    assert ok2.status_code == 200
    dup_upd = client.put(f"/contacts/{ok2.json()['id']}", json={
        "name": "Secondary", "country_code": "+91", "phone": "9811122233", "relationship": "Friend", "priority": 2
    }, headers=h)
    assert dup_upd.status_code == 409


def test_multi_contact_selection_and_isolation(client):
    h1 = _register_headers(client, "sel1")
    h2 = _register_headers(client, "sel2")

    c1 = client.post("/contacts", json={"name": "A", "country_code": "+91", "phone": "9000000001", "priority": 1}, headers=h1).json()
    c2 = client.post("/contacts", json={"name": "B", "country_code": "+91", "phone": "9000000002", "priority": 2}, headers=h1).json()
    c3 = client.post("/contacts", json={"name": "C", "country_code": "+91", "phone": "9000000003", "priority": 3}, headers=h1).json()

    # Select multiple (c1 and c3, unselecting c2)
    sel_res = client.put("/contacts/selection", json={"selected_ids": [c1["id"], c3["id"]]}, headers=h1)
    assert sel_res.status_code == 200
    by_id = {c["id"]: c["is_selected"] for c in sel_res.json()}
    assert by_id == {c1["id"]: True, c2["id"]: False, c3["id"]: True}

    # User 2 cannot select User 1's contact
    bad_sel = client.put("/contacts/selection", json={"selected_ids": [c1["id"]]}, headers=h2)
    assert bad_sel.status_code == 404


def test_contact_settings_calling_location_sharing_and_consent(client):
    h = _register_headers(client, "settings")

    init = client.get("/contacts/settings", headers=h)
    assert init.status_code == 200
    init_j = init.json()
    assert init_j["emergency_calling_enabled"] is False
    assert init_j["location_sharing_enabled"] is True
    assert init_j["consent_accepted"] is False
    assert "Privacy Notice" in init_j["privacy_notice"]

    # Reject invalid sharing mode
    bad_mode = client.put("/contacts/settings", json={"location_sharing_mode": "INVALID_MODE"}, headers=h)
    assert bad_mode.status_code == 422

    # Enable calling, set ACTIVE_JOURNEY mode, accept consent
    upd = client.put("/contacts/settings", json={
        "emergency_calling_enabled": True,
        "call_priority_only": True,
        "location_sharing_enabled": True,
        "location_sharing_mode": "ACTIVE_JOURNEY",
        "consent_accepted": True,
    }, headers=h)
    assert upd.status_code == 200
    u_j = upd.json()
    assert u_j["emergency_calling_enabled"] is True
    assert u_j["location_sharing_mode"] == "ACTIVE_JOURNEY"
    assert u_j["consent_accepted"] is True
    assert u_j["consent_timestamp"] is not None


def test_contact_dry_run_never_creates_sos_or_incident(client):
    h = _register_headers(client, "dryrun")

    c1 = client.post("/contacts", json={
        "name": "Sister", "country_code": "+91", "phone": "9123456789", "relationship": "Family", "priority": 1, "is_selected": True
    }, headers=h).json()
    c2 = client.post("/contacts", json={
        "name": "Colleague", "country_code": "+91", "phone": "9123456780", "relationship": "Colleague", "priority": 2, "is_selected": False
    }, headers=h).json()

    client.put("/contacts/settings", json={
        "emergency_calling_enabled": True,
        "call_priority_only": True,
        "location_sharing_enabled": False,
        "consent_accepted": True,
    }, headers=h)

    dry = client.post("/contacts/test", json={"lat": 18.52, "lng": 73.85}, headers=h)
    assert dry.status_code == 200
    report = dry.json()
    assert report["is_dry_run"] is True
    assert report["real_alert_sent"] is False
    assert report["status"] == "DRY_RUN_READY"
    assert report["selected_count"] == 1
    assert report["total_contacts"] == 2
    assert report["primary_contact"]["id"] == c1["id"]
    assert report["tested_contacts"][0]["would_receive_call"] is True
    assert "Location sharing disabled" in report["simulated_message_preview"]

    # Confirm ZERO real SOS alerts or incidents were created
    assert client.get("/sos/history", headers=h).json() == []
    assert client.get("/incidents", headers=h).json() == []
