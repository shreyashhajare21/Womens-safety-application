package com.safeher.app.service

import com.google.android.gms.location.Priority
import android.hardware.SensorManager

/**
 * Encapsulates the runtime configuration computed by [AdaptiveMonitoringPolicy].
 */
data class MonitoringRuntimeConfig(
    val locationIntervalMs: Long,
    val minUpdateIntervalMs: Long,
    val locationPriority: Int,
    val sensorDelay: Int,
    val minInferenceIntervalMs: Long,
    val motionDeltaThreshold: Double,
    val policyReason: String
)

/**
 * Computes battery-aware, context-sensitive monitoring intervals based on journey state,
 * risk level, battery status, and active emergency overrides.
 *
 * Guarantees:
 * 1. Life-critical safety functions (SOS, fall detection, high risk) ALWAYS override
 *    power-saving to high-vigilance tracking.
 * 2. When idle and stationary, battery drain is minimized by transitioning to balanced power
 *    accuracy and throttling redundant ML inferences.
 * 3. Never silently disables safety monitoring during low battery.
 */
object AdaptiveMonitoringPolicy {

    const val PROFILE_BATTERY_SAVER = "BATTERY_SAVER"
    const val PROFILE_BALANCED = "BALANCED"
    const val PROFILE_HIGH_VIGILANCE = "HIGH_VIGILANCE"

    fun computeConfig(
        hasActiveJourney: Boolean,
        isRouteDeviated: Boolean,
        isAlertingOrEmergency: Boolean,
        riskLevel: String,
        isPowerSaveMode: Boolean = false,
        batteryPercent: Int = 100,
        userProfile: String = PROFILE_BALANCED,
        isLiveSharingActive: Boolean = false,
        liveSharingIntervalMs: Long = 10_000L
    ): MonitoringRuntimeConfig {

        // 1. Critical Emergency Override: Highest priority, zero throttling
        if (isAlertingOrEmergency || riskLevel == "CRITICAL") {
            return MonitoringRuntimeConfig(
                locationIntervalMs = 2_000L,
                minUpdateIntervalMs = 1_000L,
                locationPriority = Priority.PRIORITY_HIGH_ACCURACY,
                sensorDelay = SensorManager.SENSOR_DELAY_GAME,
                minInferenceIntervalMs = 2_000L,
                motionDeltaThreshold = 1.0,
                policyReason = "EMERGENCY_CRITICAL_OVERRIDE"
            )
        }

        // 1b. Active Emergency Live Location Sharing Override: Configurable interval (5s..120s)
        if (isLiveSharingActive) {
            val safeInterval = liveSharingIntervalMs.coerceIn(5_000L, 120_000L)
            return MonitoringRuntimeConfig(
                locationIntervalMs = safeInterval,
                minUpdateIntervalMs = (safeInterval / 2L).coerceAtLeast(2_500L),
                locationPriority = Priority.PRIORITY_HIGH_ACCURACY,
                sensorDelay = SensorManager.SENSOR_DELAY_UI,
                minInferenceIntervalMs = safeInterval,
                motionDeltaThreshold = 2.0,
                policyReason = "LIVE_LOCATION_SHARING_ACTIVE"
            )
        }

        // 2. High Risk or Route Deviation
        if (riskLevel == "HIGH_RISK" || isRouteDeviated) {
            return MonitoringRuntimeConfig(
                locationIntervalMs = 5_000L,
                minUpdateIntervalMs = 3_000L,
                locationPriority = Priority.PRIORITY_HIGH_ACCURACY,
                sensorDelay = SensorManager.SENSOR_DELAY_UI,
                minInferenceIntervalMs = 5_000L,
                motionDeltaThreshold = 2.0,
                policyReason = "HIGH_RISK_OR_DEVIATED"
            )
        }

        val isBatteryConstrained = isPowerSaveMode || batteryPercent <= 15 || userProfile == PROFILE_BATTERY_SAVER

        // 3. Active Journey on Route
        if (hasActiveJourney) {
            return if (isBatteryConstrained) {
                MonitoringRuntimeConfig(
                    locationIntervalMs = 30_000L,
                    minUpdateIntervalMs = 15_000L,
                    locationPriority = Priority.PRIORITY_HIGH_ACCURACY,
                    sensorDelay = SensorManager.SENSOR_DELAY_NORMAL,
                    minInferenceIntervalMs = 25_000L,
                    motionDeltaThreshold = 3.5,
                    policyReason = "ACTIVE_JOURNEY_POWER_AWARE"
                )
            } else {
                MonitoringRuntimeConfig(
                    locationIntervalMs = 15_000L,
                    minUpdateIntervalMs = 8_000L,
                    locationPriority = Priority.PRIORITY_HIGH_ACCURACY,
                    sensorDelay = SensorManager.SENSOR_DELAY_UI,
                    minInferenceIntervalMs = 12_000L,
                    motionDeltaThreshold = 2.5,
                    policyReason = "ACTIVE_JOURNEY_BALANCED"
                )
            }
        }

        // 4. Idle / No Active Journey (Stationary or routine background)
        return if (isBatteryConstrained) {
            MonitoringRuntimeConfig(
                locationIntervalMs = 180_000L, // 3 minutes
                minUpdateIntervalMs = 90_000L,
                locationPriority = Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                sensorDelay = SensorManager.SENSOR_DELAY_NORMAL,
                minInferenceIntervalMs = 120_000L,
                motionDeltaThreshold = 5.0,
                policyReason = "IDLE_BATTERY_SAVER"
            )
        } else if (userProfile == PROFILE_HIGH_VIGILANCE || riskLevel == "ELEVATED_RISK") {
            MonitoringRuntimeConfig(
                locationIntervalMs = 30_000L,
                minUpdateIntervalMs = 15_000L,
                locationPriority = Priority.PRIORITY_HIGH_ACCURACY,
                sensorDelay = SensorManager.SENSOR_DELAY_UI,
                minInferenceIntervalMs = 20_000L,
                motionDeltaThreshold = 3.0,
                policyReason = "IDLE_HIGH_VIGILANCE"
            )
        } else {
            // Default BALANCED Idle
            MonitoringRuntimeConfig(
                locationIntervalMs = 90_000L, // 90 seconds
                minUpdateIntervalMs = 45_000L,
                locationPriority = Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                sensorDelay = SensorManager.SENSOR_DELAY_NORMAL,
                minInferenceIntervalMs = 60_000L,
                motionDeltaThreshold = 4.0,
                policyReason = "IDLE_BALANCED"
            )
        }
    }
}

