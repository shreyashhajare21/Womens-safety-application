package com.safeher.app.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.AuthTokenStore
import com.safeher.app.data.GuardianState
import com.safeher.app.network.LocationRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import com.safeher.app.network.SosRequest
import com.safeher.app.network.SyncBatchRequest

/**
 * Drains queued offline GPS fixes (including live sharing fixes with accuracy & session ID)
 * and queued SOS events via /sync/batch as soon as connectivity returns.
 */
class LocationSyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val token = Session.token ?: AuthTokenStore.load(applicationContext)
        if (token.isNullOrBlank()) return Result.retry()
        Session.token = token

        val db = AppDatabase.getInstance(applicationContext)
        val locDao = db.queuedLocationDao()
        val sosDao = db.queuedSosDao()

        val pendingLocs = locDao.getAll()
        val pendingSos = sosDao.getAll()
        if (pendingLocs.isEmpty() && pendingSos.isEmpty()) return Result.success()

        val activeShareSessionId = GuardianState.locationSharing.value.sessionPublicId

        val ok = runCatching {
            RetrofitClient.api.syncBatch(
                "Bearer $token",
                SyncBatchRequest(
                    locations = pendingLocs.map {
                        LocationRequest(
                            lat = it.lat,
                            lng = it.lng,
                            speed_mps = it.speedMps,
                            was_offline = true,
                            timestamp = EmergencyLocationSharingPolicy.formatUtcIso(it.capturedAtEpochMs),
                            client_id = it.clientId.ifBlank { null },
                            accuracy_m = it.accuracyM?.toDouble(),
                            sharing_session_id = it.sharingSessionId ?: activeShareSessionId
                        )
                    },
                    sos_events = pendingSos.map {
                        SosRequest(it.lat, it.lng, it.reason, it.riskScore, delivered_via = "queued_offline")
                    }
                )
            )
        }.isSuccess

        if (ok) {
            locDao.deleteByIds(pendingLocs.map { it.id })
            sosDao.deleteByIds(pendingSos.map { it.id })
        }
        GuardianState.setQueuedPoints(locDao.count())

        return if (ok) Result.success() else Result.retry()
    }
}
