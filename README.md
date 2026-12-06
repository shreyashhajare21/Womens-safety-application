# SafeHer+ — Full Project Package

Three pieces. Read this first so you know exactly what's real, tested
functionality vs. what needs a step you'll have to do yourself (compiling
the Android app — this sandbox has no Android SDK).

## 1. `demo/safeher_app.html` — a real web app, not a slider simulation

Open it on your **phone's browser** (Chrome on Android works best) for the
full effect — desktop works too but obviously has no accelerometer.

On the **Dashboard** tab, "Live Detection Systems" has three real toggles:

- **🎙️ Voice trigger** — uses the actual Web Speech API. Say "save me,"
  "help me," "bachao," or "emergency" (editable list) and it fires the same
  countdown/escalation pipeline as a detected fall. *Honest limit:*
  Chrome's speech recognizer streams audio to a cloud service to transcribe
  it, so this specific channel needs a network connection — it is not the
  offline path. True offline keyword spotting is a native-app capability;
  see `VoiceTriggerService.kt` below.
- **📳 Motion sensors** — uses the real `DeviceMotion` API and runs the
  identical 3-phase fall heuristic (free-fall → impact → stillness) as the
  Android service, on real accelerometer data.
- **📍 Live GPS** — uses the real `Geolocation` API (`watchPosition`). GPS
  itself needs zero internet; your phone's chip computes a fix from
  satellites alone.

Everything else — the risk engine, journey/route suggestion, risk-zone map,
behavioral-profile learning simulator, incident history, admin dashboard,
offline queueing — works exactly as before, running entirely client-side
in the page (no backend required to explore it, though it can optionally
talk to the real backend below if you run one and are on the same
network — there's no config UI for that yet, it's a `fetch` base URL
you'd wire in if you want that specific integration).

**One structural honesty note:** a browser page cannot send SMS silently —
there is no such API, by design, for security reasons. The web app's
offline path queues alerts and auto-syncs the moment connectivity returns.
*Guaranteed* delivery over bare cellular signal with no data connection at
all is a native-app-only capability (`SmsFallbackSender.kt` below).

## 2. `backend/main.py` + `ml/` — real, tested risk-engine API

Unchanged from before, still fully runnable and verified:
```bash
cd backend
pip install -r requirements.txt
uvicorn main:app --reload --port 8000
```
`http://127.0.0.1:8000/docs` for interactive Swagger UI. Covers auth,
behavioral profiling, the 5-level risk engine, journeys, risk zones,
incidents, offline batch sync, admin stats — see in-file docstrings.
`spring-boot-equivalent-notes.md` explains how to describe/rebuild this as
Java + Spring Boot + MySQL for your report.

## 3. `android/` — native Kotlin source, the only path to *guaranteed*
offline voice + SMS

This is what actually delivers everything with zero compromises, but it
needs Android Studio + the Android SDK to compile — neither exists in this
sandbox, so I could write and structure it correctly but not build you an
APK.

New/changed this round:
- **`VoiceTriggerService.kt`** — uses Android's `SpeechRecognizer` with
  `EXTRA_PREFER_OFFLINE`. Read the doc comment at the top of that file
  carefully: Android will use an on-device model *if* the phone has one
  installed for the chosen language, but silently falls back to the normal
  (often cloud) recognizer otherwise — that's a real OS/OEM limitation,
  not a shortcut in this code. For a deployment that must guarantee
  offline detection regardless of device, swap this class for a dedicated
  wake-word engine like **Picovoice Porcupine** or **Vosk**, which ship
  their own small on-device model. Everything downstream (escalation,
  SMS fallback, offline queue) stays identical either way.
- **`EscalationManager.kt`** — the countdown/cancel/delivery logic used to
  live inside `SensorMonitorService`; it's now shared, so fall detection
  and voice detection (and anything added later) behave identically and
  can't double-fire each other.
- **`SmsFallbackSender.kt`** — genuinely offline-capable delivery: SMS
  rides the basic cellular signaling channel, not mobile data, so it's
  the real answer to "track her with no network," as long as there's any
  cell signal at all. True zero-signal (no cell, no WiFi at all)
  transmission isn't possible for any app — that's a hardware limit.
- Everything from the previous round is unchanged: `LocationTrackingService.kt`
  (always logs GPS locally first), `SensorMonitorService.kt` (fall
  detection + `/risk/assess`), `LocationSyncWorker.kt` + `NetworkMonitor.kt`
  (auto-sync the offline queue), `BootReceiver.kt` (survives reboots),
  `GuardianStatusScreen.kt` (no button — display only).

**To open it:** Android Studio → Open → select `android/`. Needs SDK 34 +
a Maps API key.

## Suggested viva flow
1. Open `safeher_app.html` on your phone. Tap "Enable Voice Detection,"
   say "help me" out loud, watch the countdown banner appear and cancel it.
2. Tap "Enable Motion Sensors," give the phone a firm shake/drop motion —
   watch the sparkline spike and, if held still afterward, the fall
   countdown trigger.
3. Tap "Enable Real GPS" and walk around — the dot on the Journey map
   follows your actual position.
4. Switch network mode to "No signal," trigger another alert, show it
   queuing instead of failing silently; switch back to see the sync toast.
5. Zones tab — run the 7-day behavioral-profile simulation, then use the
   Familiarity Checker to show the risk engine's actual location/time logic.
6. Open the Android Studio project and walk through `VoiceTriggerService.kt`
   and `EscalationManager.kt` as the real native implementation.
