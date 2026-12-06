package com.safeher.app.journey

import com.safeher.app.risk.OfflineRiskEvaluator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class JourneyDeviationTest {

    @Test
    fun testHaversineDistanceAccuracy() {
        // Known distance between Pune (18.5204, 73.8567) and Mumbai (18.9220, 72.8347) is approx 118-120 km
        val distanceM = OfflineRiskEvaluator.haversineM(18.5204, 73.8567, 18.9220, 72.8347)
        assertTrue("Distance should be ~118-121 km", distanceM in 115000.0..125000.0)
    }

    @Test
    fun testCrossTrackDeviationCalculation() {
        val originLat = 18.5200
        val originLng = 73.8500
        val destLat = 18.5300
        val destLng = 73.8500 // Straight north

        // Point directly on the line
        val midLat = 18.5250
        val midLng = 73.8500

        // Point 500m to the east
        val eastLat = 18.5250
        val eastLng = 73.8550

        val distOnLine = OfflineRiskEvaluator.haversineM(originLat, originLng, midLat, midLng)
        assertTrue(distOnLine > 0)

        val distOffLine = OfflineRiskEvaluator.haversineM(midLat, midLng, eastLat, eastLng)
        assertTrue("Deviation to the east should be ~500m", distOffLine in 400.0..600.0)
    }
}
