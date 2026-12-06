package com.safeher.app.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.GuardianState
import com.safeher.app.network.LocationRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import com.safeher.app.network.SosRequest
import com.safeher.app.network.SyncBatchRequest

/**
 * Drains everything that piled up locally while offline — both
 * [com.safeher.app.data.QueuedLocationEntity] GPS fixes and
 * [com.safeher.app.data.QueuedSosEntity] auto-SOS events already sent via
 * SMS in the moment — and uploads them in one batch via /sync/batch as
 * soon as connectivity returns, so the backend's incident history, risk
 * model, and admin dashboard all catch up.
 *
 * Scheduled whenever GuardianState.isOnline flips back to true (see
 * LocationTrackingService's collector on that StateFlow).
 */
class LocationSyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val db = AppDatabase.getInstance(applicationContext)
        val locDao = db.queuedLocationDao()
        val sosDao = db.queuedSosDao()

        val pendingLocs = locDao.getAll()
        val pendingSos = sosDao.getAll()
        if (pendingLocs.isEmpty() && pendingSos.isEmpty()) return Result.success()

        val ok = runCatching {
            RetrofitClient.api.syncBatch(
                Session.bearer,
                SyncBatchRequest(
                    locations = pendingLocs.map { LocationRequest(it.lat, it.lng, was_offline = true) },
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
