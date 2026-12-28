package com.safeher.app.service

import com.google.android.gms.location.Priority
import org.junit.Assert.*
import org.junit.Test

class EmergencyLocationSharingPolicyTest {

    @Test
    fun googleMapsUrlWorksWithoutApiKeyAndRejectsInvalidCoordinates() {
        val url = EmergencyLocationSharingPolicy.buildGoogleMapsUrl(18.520412, 73.856743)
        assertEquals("https://www.google.com/maps/search/?api=1&query=18.520412,73.856743", url)
        assertFalse(url!!.contains("key="))

        assertNull(EmergencyLocationSharingPolicy.buildGoogleMapsUrl(0.0, 0.0))
        assertNull(EmergencyLocationSharingPolicy.buildGoogleMapsUrl(95.0, 73.8))
        assertNull(EmergencyLocationSharingPolicy.buildGoogleMapsUrl(Double.NaN, 73.8))
        assertNull(EmergencyLocationSharingPolicy.buildGoogleMapsUrl(null, 73.8))
    }

    @Test
    fun accuracyValidationFiltersInaccurateFixes() {
        assertTrue(EmergencyLocationSharingPolicy.isAccuracyAcceptable(12.5f))
        assertTrue(EmergencyLocationSharingPolicy.isAccuracyAcceptable(150.0f))
        assertTrue(EmergencyLocationSharingPolicy.isAccuracyAcceptable(null))
        assertFalse(EmergencyLocationSharingPolicy.isAccuracyAcceptable(320.0f))
        assertFalse(EmergencyLocationSharingPolicy.isAccuracyAcceptable(-5.0f))
        assertFalse(EmergencyLocationSharingPolicy.isAccuracyAcceptable(Float.NaN))
    }

    @Test
    fun trackingUrlResolutionExpiryAndServerAutoStopStates() {
        assertEquals(
            "http://10.0.2.2:8000/track/abc123",
            EmergencyLocationSharingPolicy.resolveAbsoluteTrackingUrl("/track/abc123", "http://10.0.2.2:8000/")
        )
        assertEquals(
            "https://api.safeher.org/track/tok",
            EmergencyLocationSharingPolicy.resolveAbsoluteTrackingUrl("https://api.safeher.org/track/tok", "http://10.0.2.2:8000/")
        )

        assertTrue(EmergencyLocationSharingPolicy.shouldAutoStopForServerStatus("expired"))
        assertTrue(EmergencyLocationSharingPolicy.shouldAutoStopForServerStatus("revoked"))
        assertTrue(EmergencyLocationSharingPolicy.shouldAutoStopForServerStatus("resolved"))
        assertTrue(EmergencyLocationSharingPolicy.shouldAutoStopForServerStatus("stopped"))
        assertFalse(EmergencyLocationSharingPolicy.shouldAutoStopForServerStatus("active"))

        val pastExpiry = 1_700_000_000_000L
        assertTrue(EmergencyLocationSharingPolicy.isSessionExpired(pastExpiry, pastExpiry + 1000L))
        assertFalse(EmergencyLocationSharingPolicy.isSessionExpired(pastExpiry + 60_000L, pastExpiry))
    }

    @Test
    fun adaptiveMonitoringHonorsConfigurableLiveSharingIntervalAndEmergencyOverride() {
        // Configurable live sharing interval overrides idle power saver mode
        val shareCfg = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = false,
            isRouteDeviated = false,
            isAlertingOrEmergency = false,
            riskLevel = "NORMAL",
            isPowerSaveMode = true,
            isLiveSharingActive = true,
            liveSharingIntervalMs = 10_000L
        )
        assertEquals(10_000L, shareCfg.locationIntervalMs)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, shareCfg.locationPriority)
        assertEquals("LIVE_LOCATION_SHARING_ACTIVE", shareCfg.policyReason)

        // Critical emergency still upgrades further to 2s
        val sosCfg = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = false,
            isRouteDeviated = false,
            isAlertingOrEmergency = true,
            riskLevel = "CRITICAL",
            isLiveSharingActive = true,
            liveSharingIntervalMs = 15_000L
        )
        assertEquals(2_000L, sosCfg.locationIntervalMs)
        assertEquals("EMERGENCY_CRITICAL_OVERRIDE", sosCfg.policyReason)

        // When sharing stops in background idle mode, interval reverts to battery-friendly idle
        val idleCfg = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = false,
            isRouteDeviated = false,
            isAlertingOrEmergency = false,
            riskLevel = "NORMAL",
            isPowerSaveMode = false,
            isLiveSharingActive = false,
            liveSharingIntervalMs = 10_000L
        )
        assertEquals(90_000L, idleCfg.locationIntervalMs)
        assertEquals("IDLE_BALANCED", idleCfg.policyReason)
    }

    @Test
    fun intervalSanitizationAndUtcTimestampRoundTrip() {
        assertEquals(5, EmergencyLocationSharingPolicy.sanitizeIntervalSeconds(1))
        assertEquals(120, EmergencyLocationSharingPolicy.sanitizeIntervalSeconds(600))
        assertEquals(15, EmergencyLocationSharingPolicy.sanitizeIntervalSeconds(15))

        val originalSecEpoch = 1_766_750_000_000L
        val iso = EmergencyLocationSharingPolicy.formatUtcIso(originalSecEpoch)
        val parsed = EmergencyLocationSharingPolicy.parseUtcIsoToEpochMs(iso)
        assertEquals(originalSecEpoch, parsed)

        assertTrue(EmergencyLocationSharingPolicy.shouldAutoStopForServerStatus("REVOKED"))
        assertTrue(EmergencyLocationSharingPolicy.shouldAutoStopForServerStatus("not_found"))
    }
}
