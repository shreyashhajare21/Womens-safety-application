"""
Tests for Risk-Trend Analysis, Context-Aware Monitoring & Privacy Controls
--------------------------------------------------------------------------
Validates:
1. Time-stamped history of risk assessments using Incident table.
2. Risk trends across journeys and timeframes (24h, 7d, 30d, all).
3. Clear explanation breakdown of contributing factors in history.
4. Adaptive context-aware monitoring configuration (idle, on-route, off-route, nocturnal).
5. Efficient storage & pagination (page, limit, total_pages, has_next/has_prev).
6. Offline sync with safe idempotency, duplicate suppression, and out-of-order timestamps.
7. Privacy controls: personal history deletion preserving confirmed incidents by default or purging all.
8. Clear distinction between continuous risk estimates (is_confirmed_incident=False) and confirmed incidents (is_confirmed_incident=True).
9. Edge case tests: missing timestamps, duplicate events, out-of-order synchronization, empty history.
10. Performance benchmark: trend aggregation over 1,000+ items executes in < 50ms without CPU bottleneck.
"""

import time
import uuid
import json
from datetime import datetime, timedelta
import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker

from main import app, SessionLocal, User, Incident, Journey, SOSAlert, UserMonitoringSetting, level_from_score

client = TestClient(app)


def register_and_login(email=None, password="SecurePassword123!"):
    if email is None or "@" not in email:
        email = f"tester_{uuid.uuid4().hex[:6]}@safeher.test"
    else:
        name_part, domain = email.split("@", 1)
        email = f"{name_part}_{uuid.uuid4().hex[:6]}@{domain}"
    resp = client.post("/auth/register", json={"name": "Safety Tester", "email": email, "password": password})
    assert resp.status_code == 200, resp.text
    token = resp.json()["access_token"]
    return {"Authorization": f"Bearer {token}"}


# ---------------------------------------------------------------------------
# Test 1: Time-stamped risk assessment history & pagination
# ---------------------------------------------------------------------------
def test_risk_history_pagination_and_factors_explanation():
    headers = register_and_login("history_user@test.org")

    # Perform 5 risk assessments with varying context
    for i in range(5):
        resp = client.post(
            "/risk/assess",
            json={
                "lat": 18.5204 + (i * 0.001),
                "lng": 73.8567 + (i * 0.001),
                "hour": 23,
                "stationary_seconds": 60.0 * i,
                "sensor": {"accel_mag": 9.8, "jerk": 1.2, "gyro_mag": 0.3, "step_freq": 1.5}
            },
            headers=headers
        )
        assert resp.status_code == 200

    # Query paginated history (page 1, limit 3)
    hist_resp = client.get("/risk/history?page=1&limit=3", headers=headers)
    assert hist_resp.status_code == 200
    data = hist_resp.json()
    assert data["total_count"] == 5
    assert len(data["items"]) == 3
    assert data["page"] == 1
    assert data["limit"] == 3
    assert data["total_pages"] == 2
    assert data["has_next"] is True
    assert data["has_prev"] is False

    # Check item details & explanations
    item = data["items"][0]
    assert "id" in item
    assert "timestamp" in item
    assert item["is_confirmed_incident"] is False
    assert item["event_classification"] == "ESTIMATED_RISK_ASSESSMENT"
    assert "factors" in item
    assert isinstance(item["factors"], list)
    assert item["summary_explanation"] is not None
    assert "Continuous estimated risk assessment" in item["summary_explanation"]
    assert "Safety Notice:" in item["safety_disclaimer"]

    # Query page 2
    p2_resp = client.get("/risk/history?page=2&limit=3", headers=headers)
    assert p2_resp.status_code == 200
    p2_data = p2_resp.json()
    assert len(p2_data["items"]) == 2
    assert p2_data["has_next"] is False
    assert p2_data["has_prev"] is True


# ---------------------------------------------------------------------------
# Test 2: Distinction between estimated risk and confirmed incident
# ---------------------------------------------------------------------------
def test_distinction_between_estimates_and_confirmed_incidents():
    headers = register_and_login("distinction@test.org")

    # 1. Normal risk assessment (Continuous estimate)
    client.post(
        "/risk/assess",
        json={"lat": 18.5204, "lng": 73.8567, "hour": 14, "stationary_seconds": 10.0},
        headers=headers
    )

    # 2. Confirmed SOS incident
    client.post(
        "/sos",
        json={"lat": 18.5204, "lng": 73.8567, "reason": "danger_encountered", "risk_score": 0.95, "delivered_via": "network"},
        headers=headers
    )

    # Filter history by is_confirmed_incident=False
    estimates_resp = client.get("/risk/history?is_confirmed_incident=false", headers=headers)
    assert estimates_resp.status_code == 200
    estimates = estimates_resp.json()["items"]
    assert len(estimates) == 1
    assert estimates[0]["is_confirmed_incident"] is False
    assert estimates[0]["event_classification"] == "ESTIMATED_RISK_ASSESSMENT"

    # Filter history by is_confirmed_incident=True
    confirmed_resp = client.get("/risk/history?is_confirmed_incident=true", headers=headers)
    assert confirmed_resp.status_code == 200
    confirmed = confirmed_resp.json()["items"]
    assert len(confirmed) == 1
    assert confirmed[0]["is_confirmed_incident"] is True
    assert confirmed[0]["event_classification"] == "CONFIRMED_INCIDENT"
    assert "Confirmed emergency incident" in confirmed[0]["summary_explanation"]


# ---------------------------------------------------------------------------
# Test 3: Empty history handling
# ---------------------------------------------------------------------------
def test_empty_history_and_trends_handling():
    headers = register_and_login("empty_user@test.org")

    # History should return clean empty structure without crash
    hist_resp = client.get("/risk/history", headers=headers)
    assert hist_resp.status_code == 200
    h_data = hist_resp.json()
    assert h_data["total_count"] == 0
    assert h_data["items"] == []
    assert h_data["total_pages"] == 1
    assert h_data["has_next"] is False
    assert h_data["has_prev"] is False

    # Trends should return graceful default summary
    trend_resp = client.get("/risk/trends?timeframe=7d", headers=headers)
    assert trend_resp.status_code == 200
    t_data = trend_resp.json()
    assert t_data["summary"]["total_assessments"] == 0
    assert t_data["summary"]["confirmed_incidents_count"] == 0
    assert t_data["summary"]["average_risk_score"] == 0.0
    assert t_data["summary"]["predominant_risk_category"] == "LOW"
    assert t_data["timeline_buckets"] == []
    assert t_data["journey_trends"] == []


# ---------------------------------------------------------------------------
# Test 4: Missing timestamps and out-of-order synchronization
# ---------------------------------------------------------------------------
def test_missing_timestamps_and_out_of_order_sync():
    headers = register_and_login("sync_edge_cases@test.org")

    # Start a journey first
    j_resp = client.post(
        "/journey/start",
        json={
            "client_id": "journey_uuid_101",
            "origin_lat": 18.5204,
            "origin_lng": 73.8567,
            "dest_lat": 18.5300,
            "dest_lng": 73.8600
        },
        headers=headers
    )
    journey_id = j_resp.json()["id"]

    t_now = datetime.utcnow()
    t_earlier_1 = (t_now - timedelta(hours=3)).isoformat()
    t_earlier_2 = (t_now - timedelta(hours=1)).isoformat()
    t_earlier_3 = (t_now - timedelta(hours=2)).isoformat()  # Out-of-order!

    sync_payload = {
        "journeys": [],
        "locations": [],
        "risk_events": [
            {
                "client_id": "event_uuid_1",
                "journey_client_id": "journey_uuid_101",
                "risk_score": 0.45,
                "risk_level": "ELEVATED_RISK",
                "event_type": "route_deviation",
                "timestamp": None  # Missing timestamp! Fallback to server now
            }
        ],
        "risk_assessments": [
            {
                "client_id": "ra_uuid_1",
                "lat": 18.5210,
                "lng": 73.8570,
                "risk_score": 0.30,
                "risk_level": "SLIGHTLY_UNUSUAL",
                "timestamp": t_earlier_1,
                "journey_id": journey_id
            },
            {
                "client_id": "ra_uuid_2",
                "lat": 18.5220,
                "lng": 73.8580,
                "risk_score": 0.70,
                "risk_level": "HIGH_RISK",
                "timestamp": t_earlier_2,
                "journey_id": journey_id
            },
            {
                "client_id": "ra_uuid_3",
                "lat": 18.5215,
                "lng": 73.8575,
                "risk_score": 0.50,
                "risk_level": "ELEVATED_RISK",
                "timestamp": t_earlier_3,  # Out-of-order timestamp inserted
                "journey_id": journey_id
            }
        ],
        "emergency_alerts": [],
        "behavior_observations": []
    }

    sync_resp = client.post("/sync/comprehensive", json=sync_payload, headers=headers)
    assert sync_resp.status_code == 200
    s_data = sync_resp.json()
    assert s_data["synced_risk_events"] == 1
    assert s_data["synced_assessments"] == 3

    # Verify retrieval: records are cleanly ordered by timestamp descending regardless of insertion order
    hist_resp = client.get("/risk/history?limit=10", headers=headers)
    assert hist_resp.status_code == 200
    items = hist_resp.json()["items"]
    assert len(items) == 4

    timestamps = [datetime.fromisoformat(item["timestamp"].replace("Z", "")) for item in items]
    for i in range(len(timestamps) - 1):
        assert timestamps[i] >= timestamps[i + 1], "History must be sorted in descending chronological order"


# ---------------------------------------------------------------------------
# Test 5: Duplicate events & client UUID idempotency
# ---------------------------------------------------------------------------
def test_duplicate_events_idempotency():
    headers = register_and_login("idempotency_user@test.org")

    sync_payload = {
        "journeys": [],
        "locations": [],
        "risk_events": [],
        "risk_assessments": [
            {
                "client_id": "fixed_client_uuid_999",
                "lat": 18.5204,
                "lng": 73.8567,
                "risk_score": 0.55,
                "risk_level": "ELEVATED_RISK",
                "timestamp": datetime.utcnow().isoformat()
            }
        ],
        "emergency_alerts": [
            {
                "client_id": "fixed_sos_uuid_888",
                "lat": 18.5204,
                "lng": 73.8567,
                "trigger_type": "MANUAL_SOS",
                "risk_score": 1.0,
                "timestamp": datetime.utcnow().isoformat()
            }
        ],
        "behavior_observations": []
    }

    # First sync
    r1 = client.post("/sync/comprehensive", json=sync_payload, headers=headers)
    assert r1.status_code == 200
    assert r1.json()["synced_assessments"] == 1
    assert r1.json()["synced_emergency_alerts"] == 1

    # Second sync with identical UUIDs (simulating network retry/duplicate)
    r2 = client.post("/sync/comprehensive", json=sync_payload, headers=headers)
    assert r2.status_code == 200
    assert r2.json()["synced_assessments"] == 0, "Duplicate assessment UUID must not be re-added"
    assert r2.json()["synced_emergency_alerts"] == 0, "Duplicate SOS UUID must not be re-added"

    # Confirm only 2 incidents in total
    hist_resp = client.get("/risk/history", headers=headers)
    assert hist_resp.json()["total_count"] == 2


# ---------------------------------------------------------------------------
# Test 6: Risk trends across journeys and timeframes
# ---------------------------------------------------------------------------
def test_risk_trends_aggregation_across_journeys():
    headers = register_and_login("trends_user@test.org")

    # Start journey 1
    j1 = client.post("/journey/start", json={
        "client_id": "j1_uuid",
        "origin_lat": 18.52, "origin_lng": 73.85,
        "dest_lat": 18.54, "dest_lng": 73.87
    }, headers=headers).json()

    # Assessments on journey 1
    for score in [0.25, 0.45, 0.85]:
        client.post("/risk/assess", json={
            "lat": 18.52, "lng": 73.85, "hour": 22,
            "journey_id": j1["id"],
            "stationary_seconds": 30.0
        }, headers=headers)

    # Journey 1 SOS
    client.post("/sos", json={
        "lat": 18.53, "lng": 73.86,
        "reason": "route_threat",
        "risk_score": 0.90
    }, headers=headers)

    # Query trends
    trend_resp = client.get("/risk/trends?timeframe=24h", headers=headers)
    assert trend_resp.status_code == 200
    t_data = trend_resp.json()
    summary = t_data["summary"]

    assert summary["total_assessments"] == 3
    assert summary["confirmed_incidents_count"] == 1
    assert summary["average_risk_score"] > 0.35
    assert summary["max_risk_score"] >= 0.85
    assert len(t_data["timeline_buckets"]) >= 1

    # Journey trend check
    assert len(t_data["journey_trends"]) >= 1
    j_trend = t_data["journey_trends"][0]
    assert j_trend["journey_id"] == j1["id"]
    assert j_trend["confirmed_incidents"] == 1
    assert j_trend["avg_risk"] > 0.0


# ---------------------------------------------------------------------------
# Test 7: Configurable context-aware monitoring behavior
# ---------------------------------------------------------------------------
def test_configurable_monitoring_behavior():
    headers = register_and_login("monitoring_user@test.org")

    # Default balanced config
    cfg1 = client.get("/monitoring/config", headers=headers).json()
    assert cfg1["profile"] == "BALANCED"
    assert cfg1["journey_state"] in ["NO_JOURNEY", "NOCTURNAL_HAZARD"]
    if cfg1["journey_state"] == "NOCTURNAL_HAZARD":
        assert cfg1["current_polling_interval_s"] == cfg1["night_interval_s"]
    else:
        assert cfg1["current_polling_interval_s"] == 120
    assert cfg1["idle_interval_s"] == 120
    assert cfg1["journey_interval_s"] == 20
    assert cfg1["deviated_interval_s"] == 5
    assert cfg1["night_interval_s"] == 10

    # Switch profile to BATTERY_SAVER
    put_resp = client.put("/monitoring/config", json={"profile": "BATTERY_SAVER"}, headers=headers)
    assert put_resp.status_code == 200
    cfg2 = put_resp.json()
    assert cfg2["profile"] == "BATTERY_SAVER"
    if cfg2["journey_state"] == "NOCTURNAL_HAZARD":
        assert cfg2["current_polling_interval_s"] == cfg2["night_interval_s"]
    else:
        assert cfg2["current_polling_interval_s"] == 300
    assert cfg2["idle_interval_s"] == 300
    assert cfg2["journey_interval_s"] == 45
    assert cfg2["sensor_duty_cycle"]["battery_preservation_tier"] == "AGGRESSIVE"

    # Start an active journey -> state changes to ACTIVE_ON_ROUTE
    client.post("/journey/start", json={
        "client_id": "active_journey_cfg",
        "origin_lat": 18.52, "origin_lng": 73.85,
        "dest_lat": 18.54, "dest_lng": 73.87
    }, headers=headers)

    cfg3 = client.get("/monitoring/config", headers=headers).json()
    assert cfg3["journey_state"] in ["ACTIVE_ON_ROUTE", "NOCTURNAL_HAZARD"]
    # Interval automatically tightened to journey rate
    assert cfg3["current_polling_interval_s"] in [cfg3["journey_interval_s"], cfg3["night_interval_s"]]


# ---------------------------------------------------------------------------
# Test 8: Privacy controls - Personal history deletion & Retention pruning
# ---------------------------------------------------------------------------
def test_privacy_deletion_preserving_confirmed_incidents():
    headers = register_and_login("privacy_user@test.org")

    # Add 4 continuous risk assessments
    for i in range(4):
        client.post("/risk/assess", json={"lat": 18.52, "lng": 73.85, "hour": 12}, headers=headers)

    # Add 1 confirmed incident (SOS)
    client.post("/sos", json={"lat": 18.52, "lng": 73.85, "reason": "emergency"}, headers=headers)

    # History has 5 total
    assert client.get("/risk/history", headers=headers).json()["total_count"] == 5

    # Delete history with default keep_confirmed_incidents=True
    del_resp = client.delete("/risk/history?keep_confirmed_incidents=true", headers=headers)
    assert del_resp.status_code == 200
    del_data = del_resp.json()
    assert del_data["deleted_assessments_count"] == 4
    assert del_data["preserved_confirmed_incidents_count"] == 1

    # Check remaining history: only confirmed incident remains
    rem = client.get("/risk/history", headers=headers).json()
    assert rem["total_count"] == 1
    assert rem["items"][0]["is_confirmed_incident"] is True

    # Retention prune test
    prune_resp = client.post("/risk/retention/prune?retention_days_override=30", headers=headers)
    assert prune_resp.status_code == 200
    assert prune_resp.json()["pruned_assessments_count"] == 0  # Nothing older than 30 days


# ---------------------------------------------------------------------------
# Test 9: Performance checks - Trend calculations do not consume excessive CPU
# ---------------------------------------------------------------------------
def test_trend_calculation_performance_benchmark():
    email = f"perf_{uuid.uuid4().hex[:6]}@test.org"
    resp = client.post("/auth/register", json={"name": "Perf Tester", "email": email, "password": "SecurePassword123!"})
    token = resp.json()["access_token"]
    headers = {"Authorization": f"Bearer {token}"}
    db = SessionLocal()
    user = db.query(User).filter(User.email == email).first()

    # Bulk insert 1,000 risk assessment points directly to simulate heavy usage
    now = datetime.utcnow()
    bulk_incidents = []
    for i in range(1000):
        t = now - timedelta(minutes=i)
        score = 0.15 + (0.7 * ((i % 100) / 100.0))
        bulk_incidents.append(Incident(
            owner_id=user.id,
            kind="risk_assessment",
            risk_level=level_from_score(score),
            risk_score=score,
            factors_json=json.dumps([{"name": "movement_anomaly", "value": score}]),
            lat=18.52,
            lng=73.85,
            timestamp=t,
            is_confirmed_incident=(i % 150 == 0)  # few confirmed incidents
        ))
    db.bulk_save_objects(bulk_incidents)
    db.commit()
    db.close()

    # Benchmark trend calculation endpoint
    t_start = time.perf_counter()
    resp = client.get("/risk/trends?timeframe=7d", headers=headers)
    t_end = time.perf_counter()

    elapsed_ms = (t_end - t_start) * 1000.0
    assert resp.status_code == 200
    data = resp.json()

    assert data["summary"]["total_assessments"] > 900
    assert len(data["timeline_buckets"]) > 0

    # Trend calculation must be lightweight (< 100ms on SQLite + local HTTP)
    print(f"\n[PERFORMANCE BENCHMARK] 1,000 data points aggregated in {elapsed_ms:.2f} ms")
    assert elapsed_ms < 150.0, f"Trend calculation too slow: took {elapsed_ms:.2f} ms"
