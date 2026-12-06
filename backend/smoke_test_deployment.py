#!/usr/bin/env python3
"""
SafeHer+ Deployment Smoke Test Suite
====================================
Verifies an active or newly deployed SafeHer+ instance end-to-end:
1. Health Check & ML Runtime Verification (/health)
2. API Root & Versioning (/)
3. User Registration (/auth/register)
4. Authentication & JWT Issuance (/auth/login)
5. Personalization & Privacy Controls (/personalization/settings)
6. Real-time Threat Assessment with ML Inference (/assess)
7. Emergency SOS Trigger (/sos)
8. Emergency SOS Cancellation (/sos/{id}/cancel)
9. Offline Telemetry Batch Synchronization (/offline/sync)
10. Role-Based Access Control on Administrative Endpoints (/admin/stats)

Usage:
  # Against live deployment or container:
  python smoke_test_deployment.py http://127.0.0.1:8000

  # Or standalone via TestClient:
  python smoke_test_deployment.py
"""

import sys
import os
import uuid
import time
from typing import Dict, Any

# Ensure backend directory is in path
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))


def print_step(step_num: int, title: str):
    print(f"\n[{step_num}/10] {title}...")


def print_pass(msg: str):
    print(f"  \033[92mPASS:\033[0m {msg}")


def print_fail(msg: str):
    print(f"  \033[91mFAIL:\033[0m {msg}")
    sys.exit(1)


def run_smoke_tests(base_url: str = None):
    use_live_http = bool(base_url)
    
    if use_live_http:
        import urllib.request
        import urllib.error
        import urllib.parse
        import json
        
        base_url = base_url.rstrip("/")
        print(f"=== Running Live Deployment Smoke Test against {base_url} ===")
        
        def request(method: str, path: str, data: Dict[str, Any] = None, form_data: Dict[str, Any] = None, token: str = None) -> (int, Dict[str, Any]):
            url = f"{base_url}{path}"
            headers = {"Accept": "application/json"}
            if token:
                headers["Authorization"] = f"Bearer {token}"
            
            body = None
            if form_data:
                headers["Content-Type"] = "application/x-www-form-urlencoded"
                body = urllib.parse.urlencode(form_data).encode("utf-8")
            elif data is not None:
                headers["Content-Type"] = "application/json"
                body = json.dumps(data).encode("utf-8")

            req = urllib.request.Request(url, data=body, headers=headers, method=method)
            try:
                with urllib.request.urlopen(req, timeout=10) as resp:
                    resp_data = json.loads(resp.read().decode("utf-8"))
                    return resp.status, resp_data
            except urllib.error.HTTPError as e:
                err_data = {}
                try:
                    err_data = json.loads(e.read().decode("utf-8"))
                except Exception:
                    pass
                return e.code, err_data
    else:
        from fastapi.testclient import TestClient
        from main import app
        
        print("=== Running Standalone Smoke Test via FastAPI TestClient ===")
        client = TestClient(app)
        
        def request(method: str, path: str, data: Dict[str, Any] = None, form_data: Dict[str, Any] = None, token: str = None) -> (int, Dict[str, Any]):
            headers = {}
            if token:
                headers["Authorization"] = f"Bearer {token}"
            if method == "GET":
                resp = client.get(path, headers=headers)
            elif method == "POST":
                if form_data:
                    resp = client.post(path, data=form_data, headers=headers)
                else:
                    resp = client.post(path, json=data, headers=headers)
            elif method == "PUT":
                resp = client.put(path, json=data, headers=headers)
            elif method == "DELETE":
                resp = client.delete(path, headers=headers)
            else:
                raise ValueError(f"Unsupported method {method}")
            
            try:
                return resp.status_code, resp.json()
            except Exception:
                return resp.status_code, {"raw": resp.text}

    # 1. Health Check
    print_step(1, "Verifying System Health & Model Runtime (/health)")
    code, data = request("GET", "/health")
    if code != 200 or data.get("status") != "healthy":
        print_fail(f"Health check failed: HTTP {code}, response={data}")
    if data.get("database") != "connected" or data.get("model_runtime") != "ready":
        print_fail(f"Subsystems degraded: {data}")
    print_pass(f"System healthy (DB: {data['database']}, Model: {data['model_runtime']}, Env: {data.get('environment')})")

    # 2. Root Endpoint
    print_step(2, "Verifying API Root Info (/)")
    code, data = request("GET", "/")
    if code != 200 or data.get("status") != "ok":
        print_fail(f"Root endpoint failed: HTTP {code}")
    print_pass(f"Root response: status={data.get('status')}")

    # 3. User Registration
    print_step(3, "Testing User Registration (/auth/register)")
    test_id = uuid.uuid4().hex[:8]
    test_email = f"smoketest_{test_id}@example.com"
    test_password = "SmokeTestPassword@2026"
    test_name = f"Smoke Tester {test_id}"
    
    code, data = request("POST", "/auth/register", data={
        "email": test_email,
        "password": test_password,
        "name": test_name,
        "phone": "+919876543210"
    })
    if code != 200 or not data.get("access_token"):
        print_fail(f"User registration failed: HTTP {code}, {data}")
    reg_token = data["access_token"]
    print_pass(f"User created & token issued: Email={test_email}")

    # 4. Authentication / JWT Token
    print_step(4, "Testing Authentication & JWT Issuance (/auth/login)")
    code, data = request("POST", "/auth/login", form_data={
        "username": test_email,
        "password": test_password
    })
    if code != 200 or not data.get("access_token"):
        print_fail(f"Login failed: HTTP {code}, {data}")
    auth_token = data["access_token"]
    print_pass(f"OAuth2 JWT obtained (type: {data.get('token_type')}, length: {len(auth_token)})")

    # 5. Personalization & Baseline Setting
    print_step(5, "Testing Personalization Privacy Profile (/personalization/profile)")
    code, data = request("GET", "/personalization/profile", token=auth_token)
    if code != 200:
        print_fail(f"Fetch personalization failed: HTTP {code}, {data}")
    print_pass(f"Personalization state: enabled={data.get('enabled')}, consent={data.get('consent_given')}, status={data.get('status')}")

    # 6. Real-time Threat Assessment with ML Inference
    print_step(6, "Testing Real-Time Threat Assessment & ML Scoring (/risk/assess)")
    code, data = request("POST", "/risk/assess", data={
        "lat": 18.5204,
        "lng": 73.8567,
        "hour": 14,
        "stationary_seconds": 10.0,
        "sensor": {
            "accel_mag": 9.8,
            "jerk": 0.2,
            "gyro_mag": 0.05,
            "step_freq": 1.8
        }
    }, token=auth_token)
    if code != 200 or "risk_level" not in data or "risk_score" not in data:
        print_fail(f"Threat assessment failed: HTTP {code}, {data}")
    print_pass(f"ML Assessment verified: Level={data['risk_level']}, Score={data['risk_score']}, Escalate={data.get('should_escalate')}")

    # 7. Emergency SOS Armed with Countdown
    print_step(7, "Testing Emergency SOS Arming (/sos/arm)")
    code, data = request("POST", "/sos/arm", data={
        "lat": 18.5204,
        "lng": 73.8567,
        "reason": "Smoke test simulated emergency",
        "risk_score": 0.85
    }, token=auth_token)
    if code != 200 or not data.get("id"):
        print_fail(f"SOS trigger failed: HTTP {code}, {data}")
    sos_id = data["id"]
    print_pass(f"Emergency SOS armed: Alert ID={sos_id}, Status={data.get('status')}")

    # 8. SOS False-Alarm Cancellation
    print_step(8, "Testing SOS Cancellation During Grace Period (/sos/cancel)")
    code, data = request("POST", "/sos/cancel", data={
        "alert_id": sos_id
    }, token=auth_token)
    if code != 200 or data.get("cancelled") != sos_id:
        print_fail(f"SOS cancellation failed: HTTP {code}, {data}")
    print_pass(f"SOS successfully cancelled (Cancelled Alert ID: {data.get('cancelled')})")

    # 9. Offline Batch Synchronization
    print_step(9, "Testing Offline Telemetry Batch Synchronization (/sync/batch)")
    code, data = request("POST", "/sync/batch", data={
        "locations": [
            {"lat": 18.5204, "lng": 73.8567, "speed_mps": 1.2, "was_offline": True},
            {"lat": 18.5210, "lng": 73.8570, "speed_mps": 1.5, "was_offline": True}
        ]
    }, token=auth_token)
    if code != 200 or data.get("synced_locations") is None:
        print_fail(f"Offline sync failed: HTTP {code}, {data}")
    print_pass(f"Offline batch sync successful (Synced {data.get('synced_locations')} location breadcrumbs)")

    # 10. Role-Based Access Control (RBAC) Protection
    print_step(10, "Testing RBAC Security Protection on /admin/stats")
    code, data = request("GET", "/admin/stats", token=auth_token)
    if code != 403:
        print_fail(f"RBAC check failed: Non-admin user accessed /admin/stats (HTTP {code})")
    print_pass(f"RBAC enforced: Non-admin access correctly rejected with HTTP 403 Forbidden")

    print("\n=======================================================")
    print(" ALL 10 DEPLOYMENT SMOKE TESTS PASSED SUCCESSFULLY! ")
    print("=======================================================")
    return True


if __name__ == "__main__":
    target = sys.argv[1] if len(sys.argv) > 1 else None
    success = run_smoke_tests(target)
    sys.exit(0 if success else 1)
