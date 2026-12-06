package com.safeher.app.wearable

import android.content.Context
import com.safeher.app.data.GuardianState
import com.safeher.app.service.EscalationManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Collections
import java.util.LinkedHashMap

/**
 * Centrally coordinates ingestion, deduplication, debounce, and escalation
 * of events emitted from optional wearable devices.
 */
class WearableEventProcessor(
    private val context: Context? = null,
    private val debounceWindowMs: Long = 5_000L
) : WearableEventListener {

    private val _connectionState = MutableStateFlow(WearableConnectionState.DISCONNECTED)
    val connectionState: StateFlow<WearableConnectionState> = _connectionState

    private val _activeWearable = MutableStateFlow<WearableDeviceInfo?>(null)
    val activeWearable: StateFlow<WearableDeviceInfo?> = _activeWearable

    // Thread-safe LRU cache of recently processed event IDs (capacity: 250)
    private val seenEventIds = Collections.synchronizedMap(
        object : LinkedHashMap<String, Long>(250, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
                return size > 250
            }
        }
    )

    @Volatile
    private var lastEmergencyTriggerEpochMs: Long = 0L

    /**
     * Ingests and processes a wearable event.
     */
    override fun onWearableEvent(event: WearableEvent): WearableEventResult {
        return processEvent(event, System.currentTimeMillis())
    }

    /**
     * Testable entrypoint accepting injected current timestamp.
     */
    fun processEvent(event: WearableEvent, nowEpochMs: Long = System.currentTimeMillis()): WearableEventResult {
        // 1. Deduplication check
        if (seenEventIds.containsKey(event.eventId)) {
            return WearableEventResult.DroppedDuplicate(
                event.eventId,
                "Duplicate event ID detected (${event.eventId})"
            )
        }

        // 2. Data & timestamp validation
        val validation = WearableEventValidator.validateEvent(event, nowEpochMs)
        if (validation is ValidationResult.Invalid) {
            return WearableEventResult.Rejected(event.eventId, validation.reason)
        }

        // Mark as seen
        seenEventIds[event.eventId] = nowEpochMs

        // 3. Dispatch based on event type
        return when (event.eventType) {
            WearableEventType.EMERGENCY_TRIGGER -> handleEmergencyTrigger(event, nowEpochMs)
            WearableEventType.MOTION_TELEMETRY -> handleMotionTelemetry(event, nowEpochMs)
            WearableEventType.CONNECTION_CHANGE -> handleConnectionChange(event)
            WearableEventType.HEARTBEAT -> handleHeartbeat(event)
        }
    }

    private fun handleEmergencyTrigger(event: WearableEvent, nowEpochMs: Long): WearableEventResult {
        // Debounce repeated button presses within debounce window (e.g. panic spam or packet retry)
        val elapsedSinceLastEmergency = nowEpochMs - lastEmergencyTriggerEpochMs
        if (elapsedSinceLastEmergency < debounceWindowMs) {
            val remainingCooldown = debounceWindowMs - elapsedSinceLastEmergency
            return WearableEventResult.Debounced(event.eventId, remainingCooldown)
        }

        lastEmergencyTriggerEpochMs = nowEpochMs

        // If an SOS countdown or emergency alert is already active, acknowledge without double-counting
        if (EscalationManager.isAlertInProgress()) {
            return WearableEventResult.Accepted(
                event.eventId,
                "Reinforced ongoing emergency alert; countdown not reset"
            )
        }

        // Trigger standard cancelable SOS countdown (15s false-alarm grace period)
        val loc = GuardianState.lastLocation.value
        val reason = "wearable_${event.triggerDetail?.lowercase() ?: "panic_button"}"
        val title = "Emergency SOS (Wearable: ${event.deviceId})"

        val ctx = context
        if (ctx != null) {
            EscalationManager.raiseCountdown(
                context = ctx,
                riskScore = 1.0,
                reason = reason,
                title = title,
                lat = loc?.first,
                lng = loc?.second
            )
        }

        return WearableEventResult.Accepted(
            event.eventId,
            "Initiated 15-second cancelable SOS countdown via EscalationManager"
        )
    }

    private fun handleMotionTelemetry(event: WearableEvent, nowEpochMs: Long): WearableEventResult {
        val motion = event.motionSample ?: return WearableEventResult.Rejected(
            event.eventId,
            "Missing motion sample"
        )

        // Update reactive state in GuardianState if available
        motion.heartRateBpm?.let { hr ->
            GuardianState.updateWearableHeartRate(hr)
        }

        return WearableEventResult.Accepted(
            event.eventId,
            "Recorded wearable kinematics (accel=${motion.accelMagnitudeMps2}m/s2, HR=${motion.heartRateBpm}bpm)"
        )
    }

    private fun handleConnectionChange(event: WearableEvent): WearableEventResult {
        val newState = when (event.triggerDetail) {
            "CONNECTED" -> WearableConnectionState.CONNECTED
            "LINK_LOST" -> WearableConnectionState.LINK_LOST
            else -> WearableConnectionState.DISCONNECTED
        }

        _connectionState.value = newState
        val currentInfo = _activeWearable.value
        if (newState == WearableConnectionState.CONNECTED) {
            _activeWearable.value = WearableDeviceInfo(
                deviceId = event.deviceId,
                deviceName = event.metadata["deviceName"] ?: "Wearable Device",
                deviceType = event.deviceType,
                connectionState = newState,
                batteryLevelPct = event.batteryLevelPct,
                lastSeenEpochMs = event.timestampEpochMs
            )
            GuardianState.updateWearableConnection(newState, event.deviceId)
        } else {
            _activeWearable.value = currentInfo?.copy(connectionState = newState)
            GuardianState.updateWearableConnection(newState, event.deviceId)
        }

        return WearableEventResult.Accepted(
            event.eventId,
            "Connection state transitioned to $newState (Phone-only monitoring fallback ready)"
        )
    }

    private fun handleHeartbeat(event: WearableEvent): WearableEventResult {
        event.batteryLevelPct?.let { battery ->
            val cur = _activeWearable.value
            if (cur != null) {
                _activeWearable.value = cur.copy(batteryLevelPct = battery, lastSeenEpochMs = event.timestampEpochMs)
            }
            GuardianState.updateWearableBattery(battery)
        }
        return WearableEventResult.Accepted(event.eventId, "Heartbeat recorded")
    }

    fun clearCacheForTesting() {
        seenEventIds.clear()
        lastEmergencyTriggerEpochMs = 0L
    }
}

