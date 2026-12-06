package com.safeher.app.service

import com.google.android.gms.location.Priority
import android.hardware.SensorManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveMonitoringPolicyTest {

    @Test
    fun testEmergencyCriticalOverrideAlwaysMaxVigilance() {
        // Even with extreme low battery (5%) and battery saver mode active,
        // an emergency situation MUST force high accuracy and rapid 2s updates
        val config = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = false,
            isRouteDeviated = false,
            isAlertingOrEmergency = true,
            riskLevel = "CRITICAL",
            isPowerSaveMode = true,
            batteryPercent = 5,
            userProfile = AdaptiveMonitoringPolicy.PROFILE_BATTERY_SAVER
        )

        assertEquals("EMERGENCY_CRITICAL_OVERRIDE", config.policyReason)
        assertEquals(2_000L, config.locationIntervalMs)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, config.locationPriority)
        assertEquals(SensorManager.SENSOR_DELAY_GAME, config.sensorDelay)
    }

    @Test
    fun testRouteDeviationAndHighRiskEscalation() {
        val config = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = true,
            isRouteDeviated = true,
            isAlertingOrEmergency = false,
            riskLevel = "HIGH_RISK"
        )

        assertEquals("HIGH_RISK_OR_DEVIATED", config.policyReason)
        assertEquals(5_000L, config.locationIntervalMs)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, config.locationPriority)
        assertEquals(SensorManager.SENSOR_DELAY_UI, config.sensorDelay)
    }

    @Test
    fun testActiveJourneyNormalVsPowerSaver() {
        // Normal active journey
        val normalConfig = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = true,
            isRouteDeviated = false,
            isAlertingOrEmergency = false,
            riskLevel = "NORMAL",
            isPowerSaveMode = false,
            batteryPercent = 80
        )
        assertEquals("ACTIVE_JOURNEY_BALANCED", normalConfig.policyReason)
        assertEquals(15_000L, normalConfig.locationIntervalMs)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, normalConfig.locationPriority)

        // Battery-constrained active journey (low battery <= 15%)
        val powerAwareConfig = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = true,
            isRouteDeviated = false,
            isAlertingOrEmergency = false,
            riskLevel = "NORMAL",
            isPowerSaveMode = true,
            batteryPercent = 12
        )
        assertEquals("ACTIVE_JOURNEY_POWER_AWARE", powerAwareConfig.policyReason)
        assertEquals(30_000L, powerAwareConfig.locationIntervalMs)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, powerAwareConfig.locationPriority)
        assertEquals(SensorManager.SENSOR_DELAY_NORMAL, powerAwareConfig.sensorDelay)
    }

    @Test
    fun testIdleStationaryPowerSaving() {
        // Idle stationary user in balanced mode
        val idleBalanced = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = false,
            isRouteDeviated = false,
            isAlertingOrEmergency = false,
            riskLevel = "NORMAL",
            isPowerSaveMode = false,
            batteryPercent = 90
        )
        assertEquals("IDLE_BALANCED", idleBalanced.policyReason)
        assertEquals(90_000L, idleBalanced.locationIntervalMs)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, idleBalanced.locationPriority)

        // Idle stationary user in battery saver mode
        val idleSaver = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = false,
            isRouteDeviated = false,
            isAlertingOrEmergency = false,
            riskLevel = "NORMAL",
            isPowerSaveMode = true,
            batteryPercent = 10
        )
        assertEquals("IDLE_BATTERY_SAVER", idleSaver.policyReason)
        assertEquals(180_000L, idleSaver.locationIntervalMs)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, idleSaver.locationPriority)
        assertEquals(SensorManager.SENSOR_DELAY_NORMAL, idleSaver.sensorDelay)
    }

    @Test
    fun testSafetyFunctionsNeverSilentlyDisabled() {
        // Test all possible permutations with zero battery
        val configs = listOf(
            AdaptiveMonitoringPolicy.computeConfig(hasActiveJourney = false, isRouteDeviated = false, isAlertingOrEmergency = true, riskLevel = "NORMAL", batteryPercent = 1),
            AdaptiveMonitoringPolicy.computeConfig(hasActiveJourney = true, isRouteDeviated = true, isAlertingOrEmergency = false, riskLevel = "CRITICAL", batteryPercent = 1),
            AdaptiveMonitoringPolicy.computeConfig(hasActiveJourney = false, isRouteDeviated = false, isAlertingOrEmergency = false, riskLevel = "HIGH_RISK", batteryPercent = 1)
        )

        for (cfg in configs) {
            // Priority must remain high accuracy when risk or alert is active
            assertEquals(Priority.PRIORITY_HIGH_ACCURACY, cfg.locationPriority)
            assertTrue("Interval must be <= 5000ms for active threats", cfg.locationIntervalMs <= 5_000L)
        }
    }
}

