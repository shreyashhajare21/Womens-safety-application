package com.safeher.app.wearable

import java.util.UUID

/**
 * Supported wearable hardware categories.
 * Hardware is strictly optional; phone-only operation remains primary.
 */
enum class WearableDeviceType {
    WEAR_OS_WATCH,       // Wear OS smartwatches (Pixel Watch, Galaxy Watch, etc.)
    BLE_SMART_BAND,      // Bluetooth LE fitness bands / activity trackers
    BLE_PANIC_BUTTON,    // Dedicated BLE panic buttons / smart rings / SOS fobs
    SIMULATED_WEARABLE   // Software-simulated wearable for testing and verification
}

/**
 * Connection states for optional wearable devices.
 */
enum class WearableConnectionState {
    DISCONNECTED,        // No wearable connected (phone-only operation active)
    CONNECTING,          // Establishing link / service discovery
    CONNECTED,           // Actively connected, verified, and listening
    LINK_LOST            // Unexpected connection drop; fell back to phone sensors
}

/**
 * Standard classification of events emitted by optional wearables.
 */
enum class WearableEventType {
    EMERGENCY_TRIGGER,   // User-initiated distress action (button press, gesture, tap)
    MOTION_TELEMETRY,    // Wrist/body kinematics (accelerometer, gyro, step cadence)
    CONNECTION_CHANGE,   // Device connected, disconnected, or link lost
    HEARTBEAT            // Battery status, keepalive, signal RSSI ping
}

/**
 * Metadata snapshot for an optional wearable device.
 */
data class WearableDeviceInfo(
    val deviceId: String,
    val deviceName: String,
    val deviceType: WearableDeviceType,
    val connectionState: WearableConnectionState = WearableConnectionState.DISCONNECTED,
    val batteryLevelPct: Int? = null,
    val signalRssi: Int? = null,
    val isPaired: Boolean = false,
    val lastSeenEpochMs: Long = System.currentTimeMillis()
)

/**
 * Motion and biometric telemetry packet from a wearable.
 */
data class WearableMotionSample(
    val accelMagnitudeMps2: Float,
    val gyroMagnitudeRadSec: Float? = null,
    val stepCadenceHz: Float? = null,
    val heartRateBpm: Int? = null,
    val timestampEpochMs: Long = System.currentTimeMillis()
)

/**
 * Canonical event envelope for all optional wearable events.
 */
data class WearableEvent(
    val eventId: String = UUID.randomUUID().toString(),
    val deviceId: String,
    val deviceType: WearableDeviceType,
    val eventType: WearableEventType,
    val timestampEpochMs: Long = System.currentTimeMillis(),
    val triggerDetail: String? = null, // e.g. "BUTTON_DOUBLE_PRESS", "SOS_CROWN_HOLD", "FALL_DETECTED"
    val motionSample: WearableMotionSample? = null,
    val batteryLevelPct: Int? = null,
    val metadata: Map<String, String> = emptyMap()
)

/**
 * Result classification returned by the event processor.
 */
sealed class WearableEventResult {
    data class Accepted(
        val eventId: String,
        val actionTaken: String
    ) : WearableEventResult()

    data class DroppedDuplicate(
        val eventId: String,
        val reason: String
    ) : WearableEventResult()

    data class Debounced(
        val eventId: String,
        val remainingCooldownMs: Long
    ) : WearableEventResult()

    data class Rejected(
        val eventId: String,
        val rejectionReason: String
    ) : WearableEventResult()
}

