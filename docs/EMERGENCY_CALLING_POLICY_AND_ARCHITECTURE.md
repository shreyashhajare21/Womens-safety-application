# SafeHer+ Emergency Calling Policy, Integration & Limitations

## 1. Investigation: `ACTION_CALL` (`CALL_PHONE`) vs. `ACTION_DIAL`

We evaluated direct automated calling via `Intent.ACTION_CALL` (`android.permission.CALL_PHONE`) versus dialer handoff via `Intent.ACTION_DIAL`:

| Criterion | `Intent.ACTION_CALL` (`CALL_PHONE`) | `Intent.ACTION_DIAL` (Adopted Primary) |
|---|---|---|
| **Runtime Permission** | Requires `CALL_PHONE` (dangerous permission; users can deny or Android 11+ can auto-revoke). | **None required.** Always permitted across Android 8–15+. |
| **Background Execution (Android 10+ / API 29+)** | Silently starting activities from background services/coroutines is blocked by the OS unless special privileged exemptions apply. | Launched from foreground UI taps or notification `PendingIntent` actions without silent background dialing. |
| **Telecom Emergency Restrictions** | Android Telecom blocks third-party apps from directly placing `ACTION_CALL` to public emergency short-codes (`112`, `911`, `100`, etc.) and redirects to the system dialer anyway. | Works uniformly for personal emergency contacts while never attempting silent short-code calls. |
| **Google Play / Distribution Policy** | Sensitive permission review; unprompted or silent background calls violate Call/SMS and Deceptive Behavior policies. | Policy-compliant standard Android dialer intent; zero special declaration needed. |
| **User Agency & Accidental Triggers** | Risk of unintended live phone calls during false alarms, pocket triggers, or dual-SIM prompts. | Opens the pre-filled system dialer (`tel:<E.164>`) so the user explicitly confirms and presses Call. |

**Conclusion:** `CALL_PHONE` was **removed** from `AndroidManifest.xml`, silent background `ACTION_CALL` was removed from `EscalationManager`, and SafeHer+ standardizes on **`Intent.ACTION_DIAL`** with priority-ordered queue progression and Safe Test Mode.

---

## 2. What Works Automatically vs. What Requires User Interaction

### Automatic on SOS / Escalation
1. **Location Acquisition & Sharing:** Resolves the latest available GPS/Network coordinates (`GuardianState.lastLocation` / `LocationManager.getLastKnownLocation`), starts `LocationTrackingService` foreground updates, and generates both a keyless Google Maps URL (`https://www.google.com/maps/search/?api=1&query=<lat>,<lng>`) and a time-limited token-gated web link (`/track/{token}`).
2. **Backend Alert & Retry Recording:** Submits `POST /sos` with `client_id` idempotency; queues locally in Room (`QueuedSosEntity`, `LocalEmergencyAlert`) if offline and retries on network recovery via `SafeHerSyncWorker`.
3. **Priority Contact Calling Queue Preparation:** `EmergencyCallController.prepareCallingSession(...)` retrieves registered contacts from Room ordered by `priority ASC, id ASC`, inspects Telephony/SIM/Airplane Mode state, validates dialable numbers, and populates `GuardianState.emergencyCalling` + a high-priority notification (`📞 Call Primary Contact`).
4. **Notification & Message Preparation:** Formats the emergency text containing display name, status, UTC timestamp, Google Maps link, and tracking link, plus posts `💬 Send Emergency SMS` notification action.

### Requires User Interaction
1. **Placing the Phone Call (`ACTION_DIAL`):** Tapping **`📞 Open Dialer`** opens the Android Phone app pre-filled with the active priority contact (`P1 -> P2 -> ...`); the user presses Call in the system dialer.
2. **Advancing Priority Contacts:** If P1 does not answer or the call is cancelled, the user taps **`⏭ Next: P2`** (or **`↺ Restart From P1`**).
3. **Sending SMS / WhatsApp:** Tapping **`SMS`** or **`WhatsApp`** opens the pre-filled Messages / WhatsApp screen for the user to press Send (delivery status explicitly remains `UNVERIFIED` until manually marked).
4. **Cancelling Active SOS Countdown / Calling / Live Sharing:** Protected behind a two-step confirmation dialog (checkbox + `Confirm Cancel` button) to prevent pocket or struggle accidental cancellations. **`Stop Alarm`** and **`MANUAL EMERGENCY SOS`** remain one-tap accessible at all times.

---

## 3. Telephony & Edge-Case Handling
- **No SIM Card / `PHONE_TYPE_NONE`:** Detected via `TelephonyManager.simState` and `phoneType`; blocks dialer expectations cleanly with actionable fallback to Wi-Fi/ShareSheet/Offline location queue.
- **Airplane Mode:** Detected via `Settings.Global.AIRPLANE_MODE_ON`; warns user that cellular voice calls cannot connect while preserving local offline SOS queue and Wi-Fi options if Wi-Fi is re-enabled.
- **Invalid Phone Numbers:** Normalized numbers shorter than 7 digits, longer than 15 digits, empty, or all zeroes (`0000000000`) are marked `BLOCKED_INVALID_NUMBER`.
- **Safe Test Mode (`SAFE_CALL_TEST`):** Explicitly blocks public emergency short-codes (`112`, `911`, `999`, `000`, `110`, `119`, `100`, `101`, `102`, `108`, `181`, `1091`) as `BLOCKED_EMERGENCY_SHORTCODE` and allows testing priority progression and `ACTION_DIAL` pre-fill safely with non-emergency personal contacts.
- **Hardware Limitation:** Automated JVM unit tests (`EmergencyCallingPolicyTest`, 5 tests; 59 total Android unit tests) verify priority ordering, URI formatting, short-code guards, SIM/Airplane/invalid-number logic, and cancellation state transitions; **physical cellular carrier call setup and dialer behavior on dual-SIM devices must be verified manually on physical Android hardware.**
