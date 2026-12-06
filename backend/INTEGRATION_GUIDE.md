# End-to-End Integration Guide: AI-Driven Threat Detection & Risk Assessment

This document details the end-to-end integration across the **Android Native Client**, the **Transactional Backend API (FastAPI / Spring Boot equivalent)**, and the **Python Machine Learning Inference Service**.

---

## 1. System Architecture

```
+-------------------------------------------------------------+
|                  Android Native Application                 |
|  - SensorMonitorService (Motion, Gyro, Step, GPS)          |
|  - GuardianState (Reactive StateFlow & AssessmentUiState)   |
|  - GuardianStatusScreen (Jetpack Compose UI)               |
|  - Room Local Storage (LocalRiskAssessment, LocalJourney)  |
|  - WorkManager (SafeHerSyncWorker for offline sync)        |
+------------------------------+------------------------------+
                               |
                   HTTPS / JSON (Bearer JWT)
                               |
                               v
+-------------------------------------------------------------+
|               Transactional Backend API Gateway             |
|                  (FastAPI / Spring Boot)                    |
|  - Spring Security / JWT Authentication & Ownership Checks  |
|  - Journey & Geofence Context Engine                        |
|  - Cross-User Journey Isolation (403 Forbidden)             |
|  - POST /risk/assess                                        |
|  - POST /ml/risk-predict                                    |
+------------------------------+------------------------------+
                               |
                     Feature Harmonization
                               |
                               v
+-------------------------------------------------------------+
|                  Python ML Inference Engine                 |
|  - Feature Pipeline (13-feature inference vector)           |
|  - Training-Inference Parity via RobustScaler               |
|  - Isolation Forest + Fall/Physical Anomaly Classifier      |
|  - Explainable Risk Scorer (Anti-double-counting fusion)    |
+-------------------------------------------------------------+
```

---

## 2. Training-Inference Preprocessing Parity

The ML model trained in Prompt 17 expects a 13-feature input vector:

| Index | Feature Name | Description | Range / Unit | Inference Handling |
|---|---|---|---|---|
| 0 | `accel_mag` | Accelerometer resultant magnitude | $m/s^2$ (typically $0 - 50$) | Extracted from Android sensor or imputed (9.81) |
| 1 | `jerk` | Time derivative of acceleration | $m/s^3$ | Computed over delta-t or imputed (0.0) |
| 2 | `gyro_mag` | Gyroscope angular velocity magnitude | $rad/s$ | Sensor reading or imputed (0.0) |
| 3 | `step_freq` | Cadence / step frequency | $Hz$ ($0 - 4$) | Sensor reading or imputed (0.0) |
| 4 | `speed_mps` | Ground speed | $m/s$ ($0 - 50$) | GPS speed or 0.0 |
| 5 | `hour` | Hour of day | $0 - 23$ | Extracted from timestamp or client request |
| 6 | `is_night` | Night flag ($hour < 6 \lor hour \ge 22$) | $0$ or $1$ | Deterministically derived from `hour` |
| 7 | `is_weekend` | Weekend flag (Saturday/Sunday) | $0$ or $1$ | Derived from timestamp |
| 8 | `stationary_seconds` | Consecutive seconds without movement | $\ge 0$ seconds | Calculated from movement tracking |
| 9 | `in_risk_zone` | Geofence overlap with high-crime zone | $0$ or $1$ | Spatial query against `RiskZone` entity |
| 10 | `route_deviation_m` | Distance from planned route corridor | $\ge 0$ meters | Spatial query against `Journey` entity |
| 11 | `near_safe_place` | Within 200m of saved safe place | $0$ or $1$ | Spatial query against `FrequentPlace` entity |
| 12 | `battery_level` | Device battery percentage | $0.0 - 1.0$ | Telemetry value or imputed (1.0) |

**Scaler Parity:** Inference feature vectors are transformed using the exact `RobustScaler` serialized in `risk_model_bundle.joblib` during model training. Missing values are imputed using training medians and flagged in `DataQualityOut`.

---

## 3. API Specification & Request/Response Contracts

### A. Dedicated ML Prediction Service: `POST /ml/risk-predict`
Direct inference API on the machine learning model.

#### Request Schema: `MLRiskPredictionIn`
```json
{
  "accel_mag": 9.81,
  "jerk": 0.12,
  "gyro_mag": 0.05,
  "step_freq": 1.4,
  "speed_mps": 1.2,
  "hour": 22,
  "stationary_seconds": 12.0,
  "in_risk_zone": false,
  "route_deviation_m": 0.0,
  "near_safe_place": true,
  "battery_level": 0.85
}
```

#### Response Schema: `MLRiskPredictionOut`
```json
{
  "is_anomaly": false,
  "anomaly_score": 0.12,
  "predicted_risk_level": "NORMAL",
  "anomaly_type": "none",
  "imputed_fields": [],
  "quality_score": 1.0,
  "timestamp": "2026-10-20T08:50:00Z"
}
```

---

### B. Transactional Risk Assessment: `POST /risk/assess`
Orchestrates ML prediction, database contextual lookup (RiskZones, FrequentPlaces, active Journeys), correlation-dampened fusion, and explainability breakdown.

#### Headers
```http
Authorization: Bearer <jwt_access_token>
Content-Type: application/json
```

#### Request Schema: `RiskContextIn`
```json
{
  "lat": 18.5204,
  "lng": 73.8567,
  "hour": 23,
  "stationary_seconds": 320.0,
  "journey_id": 42,
  "sensor": {
    "accel_mag": 24.5,
    "jerk": 14.2,
    "gyro_mag": 3.1,
    "step_freq": 0.0
  }
}
```

#### Response Schema: `RiskAssessmentOut`
```json
{
  "risk_score": 0.78,
  "risk_level": "HIGH_RISK",
  "factors": [
    {"name": "movement_anomaly", "value": 0.85, "level": "HIGH"},
    {"name": "location_risk", "value": 0.60, "level": "MEDIUM"},
    {"name": "unusual_time", "value": 0.40, "level": "LOW"},
    {"name": "route_deviation", "value": 0.70, "level": "HIGH"},
    {"name": "prolonged_inactivity", "value": 0.35, "level": "LOW"}
  ],
  "should_escalate": true,
  "countdown_seconds": 15,
  "explanation": "High risk detected. Primary drivers: movement anomaly (0.85), route deviation (0.70). Physical fall signature detected.",
  "mitigating_factors": ["Near frequent safe place (within 180m)"],
  "escalating_factors": ["Violent acceleration impact (24.5 m/s²)", "Off planned corridor by 420m"],
  "assessment_timestamp": "2026-10-20T08:52:15.123456Z",
  "data_quality": {
    "status": "VALID",
    "confidence_score": 0.95,
    "missing_fields": [],
    "stale_fields": [],
    "notes": ["Sensor telemetry fresh (< 2s latency)"]
  }
}
```

---

## 4. Security & User Isolation Policy

1. **Authentication:** All requests must include a valid JWT token signed by `SAFEHER_SECRET_KEY` using algorithm `HS256`.
2. **Cross-User Data Isolation:** If a request includes a `journey_id`, the backend verifies that `journey.owner_id == authenticated_user.id`. If a user attempts to assess risk against another user's journey, the API rejects the request with:
   ```json
   {
     "detail": "Journey not found or does not belong to user"
   }
   ```
   with HTTP Status `403 Forbidden`.
3. **Safety Policy (SOS Independence):**
   - High or Critical risk scores initiate a `should_escalate: true` status with a 15-second cancellation grace window (`countdown_seconds: 15`).
   - The ML prediction service or risk assessment API **never** sends an SOS broadcast independently.
   - Manual SOS trigger (`POST /sos/send` or on-screen button) remains immediately available to the user at all times.

---

## 5. Android Client Integration & Offline Strategy

1. **Reactive UI (`GuardianState`):**
   - Observed by `GuardianStatusScreen` using Jetpack Compose StateFlows.
   - Distinct UI states:
     - `AssessmentUiState.Loading`: Displays progress indicator.
     - `AssessmentUiState.Success`: Displays dynamic color ring, risk score, factors list, and data quality pill.
     - `AssessmentUiState.Unavailable`: Displays descriptive notice when GPS/sensors are disabled without fabricating a score.
     - `AssessmentUiState.Error`: Displays friendly error banner on network failure or backend timeout.
2. **Offline Fallback (`OfflineRiskEvaluator`):**
   - When the network is offline or unreachable, `SensorMonitorService` intercepts the failure and invokes `OfflineRiskEvaluator`.
   - Results are persisted to Room database (`LocalRiskAssessment`) with `isProvisional = true`.
   - The UI displays an amber `PROVISIONAL (OFFLINE)` badge to distinguish it from the server-backed ML model.
3. **Queue Synchronization (`SafeHerSyncWorker`):**
   - Queued telemetry and provisional assessments are dispatched via `WorkManager` with `NetworkType.CONNECTED` constraint once connectivity is restored.

---

## 6. Configuration & Environment Variables

Create a `.env` file from `.env.example`:
```bash
SAFEHER_SECRET_KEY=use_a_strong_random_secret_in_production
SAFEHER_ALGORITHM=HS256
SAFEHER_ACCESS_TOKEN_EXPIRE_MINUTES=1440
SAFEHER_SOS_COUNTDOWN_SECONDS=15
SAFEHER_ESCALATION_STREAK_REQUIRED=2
SAFEHER_DATABASE_URL=sqlite:///./safeher.db
```

No tokens, secrets, or internal host addresses should ever be hardcoded into source files.
