package com.safeher.app.journey

import android.content.Context
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.LocalJourney
import com.safeher.app.data.LocalJourneyLocation
import com.safeher.app.data.LocalJourneyRiskEvent
import com.safeher.app.data.SyncStatus
import com.safeher.app.risk.OfflineRiskEvaluator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

data class JourneyStatusUpdate(
    val journey: LocalJourney,
    val currentLat: Double,
    val currentLng: Double,
    val deviationM: Double,
    val isDeviated: Boolean,
    val distanceToDestM: Double,
    val isArrived: Boolean
)

class JourneyManager(private val context: Context) {
    private val db = AppDatabase.getInstance(context)
    private val scope = CoroutineScope(Dispatchers.IO)

    fun observeActiveJourney(): Flow<LocalJourney?> = db.journeyDao().observeActiveJourney()

    suspend fun getActiveJourney(): LocalJourney? = db.journeyDao().getActiveJourney()

    suspend fun startJourney(
        originLat: Double,
        originLng: Double,
        destLat: Double,
        destLng: Double,
        maxDeviationM: Double = 300.0
    ): LocalJourney {
        val journey = LocalJourney(
            clientId = UUID.randomUUID().toString(),
            originLat = originLat,
            originLng = originLng,
            destLat = destLat,
            destLng = destLng,
            startedAt = System.currentTimeMillis(),
            status = "ACTIVE",
            lastLat = originLat,
            lastLng = originLng,
            lastPingAt = System.currentTimeMillis(),
            maxDeviationM = maxDeviationM,
            syncStatus = SyncStatus.PENDING
        )
        db.journeyDao().insertJourney(journey)
        return journey
    }

    suspend fun onLocationUpdate(
        lat: Double,
        lng: Double,
        speedMps: Float = 0f
    ): JourneyStatusUpdate? {
        val journey = db.journeyDao().getActiveJourney() ?: return null

        // 1. Save breadcrumb point
        val locationPoint = LocalJourneyLocation(
            clientId = UUID.randomUUID().toString(),
            journeyClientId = journey.clientId,
            lat = lat,
            lng = lng,
            speedMps = speedMps,
            timestamp = System.currentTimeMillis(),
            syncStatus = SyncStatus.PENDING
        )
        db.journeyDao().insertLocation(locationPoint)

        // 2. Compute cross-track deviation distance
        val deviationM = calculateCrossTrackDeviationM(
            lat, lng,
            journey.originLat, journey.originLng,
            journey.destLat, journey.destLng
        )

        val distanceToDestM = OfflineRiskEvaluator.haversineM(lat, lng, journey.destLat, journey.destLng)
        val isArrived = distanceToDestM <= 50.0
        val isDeviated = deviationM > journey.maxDeviationM

        // 3. Record risk event if deviated
        if (isDeviated) {
            val riskEvent = LocalJourneyRiskEvent(
                clientId = UUID.randomUUID().toString(),
                journeyClientId = journey.clientId,
                riskScore = 0.75f,
                riskLevel = "HIGH_RISK",
                eventType = "ROUTE_DEVIATION",
                lat = lat,
                lng = lng,
                timestamp = System.currentTimeMillis(),
                syncStatus = SyncStatus.PENDING
            )
            db.journeyDao().insertRiskEvent(riskEvent)
        }

        // 4. Update journey status
        val updatedJourney = journey.copy(
            lastLat = lat,
            lastLng = lng,
            lastPingAt = System.currentTimeMillis(),
            status = if (isArrived) "COMPLETED" else if (isDeviated) "ALERTED" else "ACTIVE",
            syncStatus = SyncStatus.PENDING
        )
        db.journeyDao().updateJourney(updatedJourney)

        return JourneyStatusUpdate(
            journey = updatedJourney,
            currentLat = lat,
            currentLng = lng,
            deviationM = deviationM,
            isDeviated = isDeviated,
            distanceToDestM = distanceToDestM,
            isArrived = isArrived
        )
    }

    suspend fun endJourney(journeyClientId: String) {
        val journey = db.journeyDao().getJourneyById(journeyClientId) ?: return
        val updated = journey.copy(
            status = "CANCELLED",
            syncStatus = SyncStatus.PENDING
        )
        db.journeyDao().updateJourney(updated)
    }

    /**
     * Great-circle cross-track distance formula:
     * d_xt = asin(sin(d_13 / R) * sin(theta_13 - theta_12)) * R
     */
    fun calculateCrossTrackDeviationM(
        lat: Double, lng: Double,
        originLat: Double, originLng: Double,
        destLat: Double, destLng: Double
    ): Double {
        val r = 6371000.0
        val d13 = OfflineRiskEvaluator.haversineM(originLat, originLng, lat, lng)
        val d13Rad = d13 / r

        val theta13 = initialBearing(originLat, originLng, lat, lng)
        val theta12 = initialBearing(originLat, originLng, destLat, destLng)

        val xtRad = asin(sin(d13Rad) * sin(theta13 - theta12))
        return abs(xtRad * r)
    }

    private fun initialBearing(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dlng = Math.toRadians(lng2 - lng1)
        val y = sin(dlng) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dlng)
        return atan2(y, x)
    }
}
