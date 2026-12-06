package com.safeher.app.risk

import com.safeher.app.data.LocalRiskZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineRiskEvaluatorTest {

    @Test
    fun testDaytimeNormalActivityProducesNormalRisk() {
        val result = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            speedMps = 1.2f, // Walking speed
            accelMag = 9.8f, // 1G gravity
            stationarySeconds = 10f,
            hour = 14, // 2 PM
            cachedRiskZones = emptyList(),
            isDeviatedFromRoute = false,
            isNearFrequentSafePlace = true
        )

        assertEquals("NORMAL", result.level)
        assertTrue(result.score < 0.25f)
        assertFalse(result.shouldEscalate)
    }

    @Test
    fun testMidnightInsideDangerZoneProducesCriticalRisk() {
        val zone = LocalRiskZone(
            id = 1L,
            lat = 18.5204,
            lng = 73.8567,
            radiusM = 500.0,
            riskScore = 0.90f,
            label = "High Crime Zone"
        )

        val result = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            speedMps = 0.0f,
            accelMag = 9.8f,
            stationarySeconds = 350f, // Stopped for > 5 min
            hour = 2, // 2 AM
            cachedRiskZones = listOf(zone),
            isDeviatedFromRoute = false,
            isNearFrequentSafePlace = false
        )

        assertTrue("Expected elevated/high risk at 2am in danger zone", result.score >= 0.50f)
        assertTrue(result.explanation.contains("Late night"))
        assertTrue(result.explanation.contains("High Crime Zone"))
    }

    @Test
    fun testSevereImpactOrFallTriggersEscalation() {
        val result = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            accelMag = 32.0f, // Sudden violent acceleration / fall impact
            hour = 21,
            cachedRiskZones = emptyList()
        )

        assertTrue("High impact must escalate", result.shouldEscalate)
        assertTrue(result.factors["movement_anomaly"]!! >= 0.50f)
    }

    @Test
    fun testRouteDeviationIncreasesRisk() {
        val onRoute = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            hour = 12,
            isDeviatedFromRoute = false
        )

        val offRoute = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            hour = 12,
            isDeviatedFromRoute = true,
            deviationDistanceM = 600.0
        )

        assertTrue("Deviation must increase score", offRoute.score > onRoute.score)
        assertTrue(offRoute.explanation.contains("Deviated 600m"))
    }
}
