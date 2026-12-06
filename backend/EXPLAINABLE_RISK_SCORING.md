# Explainable Risk Scoring Engine: Architecture & Technical Specification

**Project:** AI-Driven Threat Detection and Risk Assessment for Women’s Safety (SafeHer+)  
**Component:** `ExplainableRiskScorer` (`backend/explainable_risk_scorer.py`)  
**Model Integration:** Calibrated Isolation Forest Bundle (`backend/risk_model.py` / `risk_model_bundle.joblib`)  
**Status:** Tested & Verified (51/51 tests passing)

---

## 1. Overview & Core Philosophy

The **Explainable Risk Scoring Engine** provides real-time, multi-modal threat assessment by synthesizing:
1. **Unsupervised Multivariate ML Anomaly Detection** (Isolation Forest fitted on joint sensor-context space).
2. **Physical Kinematics** (Deceleration spikes, rotational jerk, and post-impact immobility).
3. **Geospatial Vulnerability** (Proximity to verified risk zones, offset by familiar safe spaces like home/work).
4. **Temporal Context** (Nocturnal hours vs. user-specific learned daily routines).
5. **Monitored Journey Dynamics** (Corridor deviation and route divergence).
6. **Deterministic Emergency Overrides** (Hardware SOS button, confirmed voice distress keywords).

### Key Architectural Tenets
- **Anti-Double-Counting:** Prevents naive summation of overlapping signals (e.g., raw acceleration and ML movement anomaly).
- **Neutral Missing Data Policy:** Missing, degraded, or stale telemetry is treated as neutral; absence of data is **never** presumed to be evidence of danger.
- **Safety Policy Enforcement:** An automated external SOS is **never** triggered solely by an AI/ML score. Escalation triggers a local 15-second cancellation countdown to eliminate false-alarm dispatch.
- **Auditable Explainability:** Every score decomposes into directional factors (`INCREASES_RISK`, `DECREASES_RISK`, `NEUTRAL`), observed vs. baseline values, and a natural-language narrative.
- **Decoupled Design:** Pure algorithmic Python component independent of web controllers, database sessions, or mobile UI.

---

## 2. Multi-Signal Fusion & Anti-Double-Counting Formulation

### 2.1 The Double-Counting Problem
The machine learning model (`risk_model.py`) evaluates a 13-dimensional vector including acceleration magnitude (`accel_mag`), rotational jerk (`jerk`), stillness duration (`stationary_seconds`), risk zone proximity (`nearest_risk_zone_dist_m`), and route deviation (`route_deviation_m`).

If a risk scoring system simply applies a linear combination:
$$\text{Risk}_{\text{naive}} = w_1 S_{\text{ML}} + w_2 S_{\text{kinematic}} + w_3 S_{\text{location}} + w_4 S_{\text{route}}$$
it commits **statistical double-counting**:
- An acute fall inflates both $S_{\text{kinematic}}$ and $S_{\text{ML}}$.
- A risk zone inflates both $S_{\text{location}}$ and $S_{\text{ML}}$.

### 2.2 Principled Anti-Double-Counting Solution
The engine decomposes inputs into orthogonal domains and applies **correlation-dampened max-pooling**:

1. **Physical Distress Channel ($S_{\text{physical}}$):**
   Kinematics and ML physical movement are highly correlated. Rather than summing them, we take the dominant physical signal plus a dampened corroboration bonus ($\gamma = 0.15$):
   $$S_{\text{physical}} = \min\left(1.0, \max(S_{\text{kin}}, 0.9 \cdot S_{\text{ML}}) + \gamma \cdot \min(S_{\text{kin}}, 0.9 \cdot S_{\text{ML}})\right)$$

2. **Environmental Context Prior ($S_{\text{context}}$):**
   A weighted synthesis of independent spatial, temporal, and route factors:
   $$S_{\text{context}} = \frac{w_{\text{loc}} S_{\text{loc}} + w_{\text{time}} S_{\text{time}} + w_{\text{route}} S_{\text{route}}}{w_{\text{loc}} + w_{\text{time}} + w_{\text{route}}}$$

3. **ML Residual Interaction ($S_{\text{ML\_residual}}$):**
   Isolates the unique multivariate patterns that the ML model detected beyond the individual univariate extremes:
   $$S_{\text{ML\_residual}} = \max\left(0.0, S_{\text{ML}} - 0.70 \cdot \max(S_{\text{kin}}, S_{\text{loc}}, S_{\text{route}})\right)$$

4. **Composite Score Synthesis:**
   $$S_{\text{fused}} = \frac{W_{\text{phys}} S_{\text{physical}} + W_{\text{ctx}} S_{\text{context}} + W_{\text{res}} S_{\text{ML\_residual}}}{W_{\text{phys}} + W_{\text{ctx}} + W_{\text{res}}}$$
   where $W_{\text{phys}} = w_{\text{kin}} + 0.6 w_{\text{ML}}$, $W_{\text{ctx}} = w_{\text{loc}} + w_{\text{time}} + w_{\text{route}}$, and $W_{\text{res}} = 0.4 w_{\text{ML}}$.

5. **Acute Physical Floor (Contextual Non-Drown-Out):**
   A severe physical struggle ($S_{\text{kin}} \ge 0.70$) or acute fall signature ($a \ge 20 \text{ m/s}^2, \Delta t_{\text{still}} \ge 8\text{s}$) must not be suppressed merely because it occurs in broad daylight or at home:
   $$S_{\text{final}} = \begin{cases} 1.0 & \text{if explicit emergency signal is active} \\ \max(S_{\text{fused}}, 0.88) & \text{if acute physical fall signature detected} \\ \max(S_{\text{fused}}, 0.80 \cdot S_{\text{kin}}) & \text{if violent physical struggle detected} \\ S_{\text{fused}} & \text{otherwise} \end{cases}$$

---

## 3. Risk Categories & Escalation Policy

| Risk Level | Score Range | Operational Meaning | Safety Escalation Action |
| :--- | :--- | :--- | :--- |
| **LOW** | $[0.00, 0.35)$ | Nominal routine, familiar location, expected motion. | No action. Silent periodic telemetry logging. |
| **MEDIUM** | $[0.35, 0.65)$ | Moderate deviation, off-hours movement, or uncorroborated single bump. | Device-local awareness. Increased GPS ping frequency. No user alert. |
| **HIGH** | $[0.65, 0.85)$ | Substantial route divergence, off-hours in risk zone, or high kinetic perturbation. | Pre-alert standby. Warning notification sent to user device. |
| **CRITICAL** | $[0.85, 1.00]$ | Acute fall signature, violent physical struggle, or explicit emergency trigger. | **Escalation Triggered:** 15-second cancellation countdown banner initiated on phone. |

### Strict Escalation & Emergency Dispatch Policy (Requirement 10)
- **Model Score Alone Never Calls 911/Contacts Directly:** An AI model is an advisory classifier, not an infallible authority. When the score reaches `CRITICAL` or an acute fall is detected, the engine flags `should_escalate = True` and sets `countdown_seconds = 15`.
- **Cancellation Window:** During the countdown, the user can cancel false alarms with one tap or a PIN/biometric check.
- **External SOS Authorization (`sos_trigger_authorized`):**
  - Evaluates to `True` **only** if:
    1. An explicit emergency signal is present (manual SOS button pressed or confirmed voice keyword "bachao"/"help me").
    2. Or, the system configuration explicitly authorizes automatic dispatch (`auto_sos_authorized = True`) AND the escalation streak requirement (consecutive high-risk assessments $\ge 2$) is met.
  - In all normal ML evaluations, `sos_trigger_authorized = False`.

---

## 4. Handling Missing, Stale, and Unreliable Data

| Telemetry Condition | Engine Handling | Impact on Score | Impact on Confidence |
| :--- | :--- | :--- | :--- |
| **Sensors Missing** (No accelerometer/gyro) | Neutrally imputed to calm resting state ($a = 9.8\text{ m/s}^2, j = 0$). | $S_{\text{kin}} = 0.0$ (Zero danger added). | Confidence reduced by $-0.25$. Status: `DEGRADED`. |
| **Location Missing** (GPS disabled/tunnel) | Spatial vulnerability set to neutral safe territory ($S_{\text{loc}} = 0.0$). | Spatial risk contribution = $0.0$. | Confidence reduced by $-0.20$. Status: `DEGRADED`. |
| **Stale GPS Ping** ($> 10$ minutes old) | Exponential decay applied: $\exp(-\Delta t / t_{\text{halflife}})$. | Spatial hazard decays toward neutral. | Confidence reduced by $-0.15$. Status: `STALE`. |
| **Extreme Out-of-Bounds** (Speed $< 0$, NaN) | Clamped to realistic physical limits; NaNs replaced by defaults. | Sanitized to nominal bounds. | Unreliable field logged. |

**Core Rule:** Missing telemetry degrades **confidence** (`confidence_score < 1.0`), but **never inflates risk**. The engine generates explicit notes in the report (e.g., *"Motion sensor telemetry unavailable; kinematic risk neutrally imputed (0.0). Missing data does not infer harm."*).

---

## 5. Risk Score vs. Calibrated Real-World Probability

A critical requirement in safety engineering is distinguishing an **Operational Risk Index** from a **Calibrated Frequentist Probability of Danger**:

### 5.1 Why the Score is NOT a Calibrated Probability of Danger
- If the system outputs a risk score of `0.85`, this does **not** mean there is an 85% statistical likelihood that the woman is currently being assaulted or injured.
- In everyday life, violent criminal assault is a low-base-rate event ($P(\text{Assault}) \approx 10^{-5}$ to $10^{-6}$ per person-hour in typical urban settings).
- By **Bayes' Theorem**:
  $$P(\text{Harm} \mid \text{Anomaly}) = \frac{P(\text{Anomaly} \mid \text{Harm}) \cdot P(\text{Harm})}{P(\text{Anomaly})}$$
  Even with a high true-positive rate ($95\%$) and a low false-positive rate ($5\%$), the posterior probability $P(\text{Harm} \mid \text{Anomaly})$ remains well under $1\%$ due to the minuscule prior $P(\text{Harm})$.

### 5.2 What the Score Actually Represents
The score is an **Operational Urgency & Anomaly Index**:
- It quantifies the degree of **kinematic anomaly, spatial vulnerability, and deviation from learned behavioral regularities**.
- A score of `0.85` signifies that the current sensory and environmental configuration resides in the top tier of distress indicators (e.g., matching a heavy physical fall or off-route journey at 3 AM).
- It serves as a trigger for **system vigilance** (prompting the user, preparing SMS fallback, and alerting guardians to check in) rather than a definitive assertion of physical violence.

---

## 6. Assumptions & Operational Limitations

1. **Hardware Motion Artifacts:** Dropping a phone onto a table, vigorous sporting activity (e.g., crossfit, dancing), or vehicular potholes can produce acceleration spikes. The post-impact stillness heuristic ($t_{\text{still}} \ge 8\text{s}$) mitigates this, but cannot eliminate all non-injury drops.
2. **Urban Canyon GPS Multipath:** In dense high-rise corridors, GPS fixes may drift several hundred meters or report artificial speeds. Stale decay and speed clamping ($60\text{ m/s}$ ceiling) protect against spurious route deviation alerts.
3. **OS-Level Sensor Throttling:** Modern mobile operating systems (Android Doze, iOS background execution limits) throttle sensor sampling rates when the screen is off unless running as a foreground service with an active notification.
4. **Behavioral Cold-Start:** For newly registered users with no logged `FrequentPlace`s or journey history, the engine relies on population defaults until personalized behavioral profiles are established.

---

## 7. Verification & Test Suite Summary

The component is verified by 14 targeted unit tests in `backend/test_explainable_risk_scorer.py` (and 51 total backend tests):

- `test_normal_daytime_routine`: Verifies score $< 0.35$, `LOW`, `COMPLETE` quality, and familiar place mitigation.
- `test_high_risk_fall_and_prolonged_stillness`: Verifies fall signature, score $\ge 0.85$, `CRITICAL`, countdown = 15s, `sos_authorized = False`.
- `test_conflicting_signals_safe_location_but_violent_struggle`: Verifies physical struggle is not suppressed by safe home location.
- `test_conflicting_signals_risk_zone_but_safe_daylight_rest`: Verifies daylight resting in familiar café near a risk zone remains controlled (`LOW`/`MEDIUM`).
- `test_missing_sensor_telemetry_neutral_policy`: Verifies missing sensors result in $S_{\text{kin}} = 0.0$ and reduced confidence, not threat.
- `test_missing_location_telemetry`: Verifies omitted GPS coordinates are neutrally imputed.
- `test_stale_location_decay`: Verifies 45-minute-old GPS ping decays spatial risk exponentially and flags `STALE`.
- `test_boundary_thresholds`: Verifies exact categorization across `LOW` ($< 0.35$), `MEDIUM` ($0.35-0.65$), `HIGH` ($0.65-0.85$), and `CRITICAL` ($\ge 0.85$).
- `test_invalid_and_extreme_inputs`: Verifies negative speeds, out-of-bounds coordinates, and NaNs/Infs are sanitized gracefully.
- `test_anti_double_counting_property`: Verifies mathematically that joint ML + kinematic alerts do not inflate score beyond physical bounds.
- `test_emergency_signal_manual_sos_override`: Verifies hardware SOS button sets score = 1.0, `CRITICAL`, `sos_authorized = True`.
- `test_emergency_signal_voice_trigger_override`: Verifies voice keyword ("help me", "bachao") activates immediate escalation.
- `test_safety_policy_streak_requirement`: Verifies streak requirement before auto-SOS authorization.
- `test_result_structure_and_serialization`: Verifies pure JSON-serializable schema and factor attributions.
