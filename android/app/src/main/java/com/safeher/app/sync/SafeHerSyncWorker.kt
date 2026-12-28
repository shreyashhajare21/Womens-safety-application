package com.safeher.app.sync

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.AuthTokenStore
import com.safeher.app.data.GuardianState
import com.safeher.app.data.LocalRiskZone
import com.safeher.app.data.SyncStatus
import com.safeher.app.network.ComprehensiveSyncRequest
import com.safeher.app.network.LocationRequest
import com.safeher.app.network.OfflineBehaviorDto
import com.safeher.app.network.OfflineEmergencyAlertDto
import com.safeher.app.network.OfflineJourneyDto
import com.safeher.app.network.OfflineRiskAssessmentDto
import com.safeher.app.network.OfflineRiskEventDto
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import java.util.concurrent.TimeUnit

class SafeHerSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    private val db = AppDatabase.getInstance(appContext)

    override suspend fun doWork(): Result {
        val token = Session.token ?: AuthTokenStore.load(applicationContext)
        if (token.isNullOrBlank()) {
            Log.w(TAG, "No authentication token present. Postponing sync.")
            return Result.retry()
        }

        return try {
            val bearer = "Bearer $token"

            // 1. Gather all pending local offline records
            val pendingJourneys = db.journeyDao().getJourneysBySyncStatus(SyncStatus.PENDING)
            val pendingLocations = db.journeyDao().getLocationsBySyncStatus(SyncStatus.PENDING)
            val pendingRiskEvents = db.journeyDao().getRiskEventsBySyncStatus(SyncStatus.PENDING)
            val pendingAssessments = db.riskAssessmentDao().getBySyncStatus(SyncStatus.PENDING)
            val pendingAlerts = db.emergencyAlertDao().getAlertsBySyncStatus(SyncStatus.PENDING)
            val pendingBehavior = db.behaviorObservationDao().getObservationsBySyncStatus(SyncStatus.PENDING)

            val totalPending = pendingJourneys.size + pendingLocations.size + pendingRiskEvents.size +
                    pendingAssessments.size + pendingAlerts.size + pendingBehavior.size

            if (totalPending > 0) {
                val syncRequest = ComprehensiveSyncRequest(
                    journeys = pendingJourneys.map {
                        OfflineJourneyDto(
                            client_id = it.clientId,
                            origin_lat = it.originLat,
                            origin_lng = it.originLng,
                            dest_lat = it.destLat,
                            dest_lng = it.destLng,
                            status = it.status.lowercase(),
                            max_deviation_m = it.maxDeviationM,
                            last_lat = it.lastLat,
                            last_lng = it.lastLng
                        )
                    },
                    locations = pendingLocations.map {
                        LocationRequest(
                            client_id = it.clientId,
                            lat = it.lat,
                            lng = it.lng,
                            speed_mps = it.speedMps.toDouble(),
                            was_offline = true,
                            journey_client_id = it.journeyClientId
                        )
                    },
                    risk_events = pendingRiskEvents.map {
                        OfflineRiskEventDto(
                            client_id = it.clientId,
                            journey_client_id = it.journeyClientId,
                            risk_score = it.riskScore.toDouble(),
                            risk_level = it.riskLevel,
                            event_type = it.eventType,
                            lat = it.lat,
                            lng = it.lng
                        )
                    },
                    risk_assessments = pendingAssessments.map {
                        OfflineRiskAssessmentDto(
                            client_id = it.clientId,
                            lat = it.lat,
                            lng = it.lng,
                            hour = it.hour,
                            risk_score = it.riskScore.toDouble(),
                            risk_level = it.riskLevel,
                            factors_json = it.factorsJson
                        )
                    },
                    emergency_alerts = pendingAlerts.map {
                        OfflineEmergencyAlertDto(
                            client_id = it.clientId,
                            lat = it.lat,
                            lng = it.lng,
                            trigger_type = it.triggerType,
                            risk_score = it.riskScore.toDouble()
                        )
                    },
                    behavior_observations = pendingBehavior.map {
                        OfflineBehaviorDto(
                            client_id = it.clientId,
                            lat = it.lat,
                            lng = it.lng,
                            hour_of_day = it.hourOfDay,
                            day_of_week = it.dayOfWeek,
                            dwell_minutes = it.dwellMinutes,
                            is_anomaly = it.isAnomaly
                        )
                    }
                )

                // 2. Perform comprehensive upload to backend
                val response = RetrofitClient.api.syncComprehensive(bearer, syncRequest)
                Log.i(TAG, "Comprehensive sync succeeded: $response")

                // 3. Mark all uploaded records as SYNCED
                if (pendingJourneys.isNotEmpty()) {
                    db.journeyDao().updateJourneysSyncStatus(pendingJourneys.map { it.clientId }, SyncStatus.SYNCED)
                }
                if (pendingLocations.isNotEmpty()) {
                    db.journeyDao().updateLocationsSyncStatus(pendingLocations.map { it.clientId }, SyncStatus.SYNCED)
                }
                if (pendingRiskEvents.isNotEmpty()) {
                    db.journeyDao().updateRiskEventsSyncStatus(pendingRiskEvents.map { it.clientId }, SyncStatus.SYNCED)
                }
                if (pendingAssessments.isNotEmpty()) {
                    db.riskAssessmentDao().updateSyncStatus(pendingAssessments.map { it.clientId }, SyncStatus.SYNCED)
                }
                if (pendingAlerts.isNotEmpty()) {
                    val syncedMsg = "Recorded on SafeHer server after offline sync (end-device push/SMS unverified)"
                    db.emergencyAlertDao().updateAlertsSyncStatus(
                        pendingAlerts.map { it.clientId },
                        SyncStatus.SYNCED,
                        syncedMsg
                    )
                    val curDelivery = GuardianState.emergencyDelivery.value
                    if (curDelivery != null && pendingAlerts.any { it.clientId == curDelivery.alertClientId }) {
                        GuardianState.updateNetworkDeliveryStatus(
                            networkState = com.safeher.app.data.NetworkDeliveryState.RECORDED_SIMULATED_UNVERIFIED,
                            detail = syncedMsg
                        )
                    }
                }
                if (pendingBehavior.isNotEmpty()) {
                    db.behaviorObservationDao().updateObservationsSyncStatus(pendingBehavior.map { it.clientId }, SyncStatus.SYNCED)
                }
            }

            // 4. Download and cache remote risk zones for offline spatial checks
            runCatching {
                val remoteZones = RetrofitClient.api.getRiskZones(bearer)
                val localZones = remoteZones.map {
                    LocalRiskZone(
                        id = it.id,
                        lat = it.lat,
                        lng = it.lng,
                        radiusM = it.radius_m,
                        riskScore = it.risk_score.toFloat(),
                        label = it.label,
                        lastCachedAt = System.currentTimeMillis()
                    )
                }
                db.riskZoneDao().insertZones(localZones)
                Log.i(TAG, "Cached ${localZones.size} remote risk zones locally.")
            }

            // 5. Sync offline Emergency Contacts & settings
            runCatching {
                com.safeher.app.data.EmergencyContactsRepository(applicationContext).syncPendingWithServer()
            }.onFailure {
                Log.w(TAG, "Contact sync deferred: ${it.message}")
            }

            GuardianState.setQueuedPoints(0)
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Sync attempt failed: ${e.message}. Will retry with backoff.")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "SafeHerSyncWorker"
        private const val UNIQUE_PERIODIC_WORK = "SafeHerPeriodicSync"
        private const val UNIQUE_EXPEDITED_WORK = "SafeHerImmediateSync"

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<SafeHerSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun enqueueImmediate(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<SafeHerSyncWorker>()
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_EXPEDITED_WORK,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
