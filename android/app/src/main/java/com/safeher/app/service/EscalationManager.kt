package com.safeher.app.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.safeher.app.R
import com.safeher.app.SafeHerApp
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.GuardianState
import com.safeher.app.data.LocalEmergencyAlert
import com.safeher.app.data.QueuedSosEntity
import com.safeher.app.data.SyncStatus
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import com.safeher.app.network.SosRequest
import com.safeher.app.receiver.CancelSosReceiver
import com.safeher.app.sync.SafeHerSyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

object PendingAlertSignal {
    val cancelRequested = MutableStateFlow(false)
}

/**
 * Centrally coordinates all automated and manual SOS escalations.
 * Follows strict offline-first guarantees:
 * - Alerts are persisted locally with unique client UUID.
 * - Displays "Saved locally — waiting for network" until backend ack.
 * - Uses native cellular SMS fallback when offline.
 */
object EscalationManager {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val nextNotificationId = AtomicInteger(2005)
    @Volatile private var alertInProgress = false
    @Volatile private var interruptedForImmediate = false

    fun isAlertInProgress() = alertInProgress

    fun cancelCountdown(context: Context) {
        interruptedForImmediate = false
        PendingAlertSignal.cancelRequested.value = true
        AlarmSirenPlayer.stop()
        GuardianState.setAlerting(false)
        GuardianState.setCountdownState(0)
        GuardianState.resetVoiceCooldown()
        alertInProgress = false
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(2001)
        }
    }

    /** Stops an active countdown without silencing a newly escalating immediate SOS. */
    fun interruptCountdownForImmediateSos(context: Context) {
        interruptedForImmediate = true
        PendingAlertSignal.cancelRequested.value = true
        GuardianState.setCountdownState(0)
        alertInProgress = false
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(2001)
        }
    }

    fun raiseImmediate(context: Context, riskScore: Double, reason: String, lat: Double?, lng: Double?, title: String = "🚨 EMERGENCY AUTO-SOS SENT") {
        AlarmSirenPlayer.startSiren(context.applicationContext, durationMs = 15_000L)
        GuardianState.setEmergencyNotice("Emergency Alert Dispatched ($reason)")
        runCatching {
            val notification = NotificationCompat.Builder(context, SafeHerApp.SOS_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText("Triggered ($reason) — alerting contacts with live location")
                .setSmallIcon(R.drawable.ic_shield)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setAutoCancel(true)
                .build()
            context.getSystemService(NotificationManager::class.java)
                ?.notify(nextNotificationId.getAndIncrement(), notification)
        }
        scope.launch {
            escalate(context, riskScore, reason, lat, lng)
        }
    }

    /** Gives the user a window to cancel false alarms before dispatch. */
    fun raiseCountdown(context: Context, riskScore: Double, reason: String, title: String, lat: Double?, lng: Double?) {
        if (alertInProgress) return
        alertInProgress = true
        interruptedForImmediate = false
        GuardianState.setAlerting(true)
        GuardianState.setCountdownState(15, title)
        PendingAlertSignal.cancelRequested.value = false
        AlarmSirenPlayer.playWarningCue()

        val cancelIntent = Intent(context, CancelSosReceiver::class.java)
        val cancelPending = PendingIntent.getBroadcast(
            context, 0, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, SafeHerApp.SOS_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("Alerting your contacts in 15s unless you cancel")
            .setSmallIcon(R.drawable.ic_shield)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .addAction(0, "I'm safe — cancel", cancelPending)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(2001, notification)

        scope.launch {
            for (remaining in 15 downTo 1) {
                if (PendingAlertSignal.cancelRequested.value) {
                    if (!interruptedForImmediate) {
                        AlarmSirenPlayer.stop()
                        GuardianState.setAlerting(false)
                        GuardianState.resetVoiceCooldown()
                    }
                    GuardianState.setCountdownState(0)
                    alertInProgress = false
                    return@launch
                }
                GuardianState.setCountdownState(remaining, title)
                delay(1000)
            }
            GuardianState.setCountdownState(0)
            if (!PendingAlertSignal.cancelRequested.value) {
                AlarmSirenPlayer.startSiren(context.applicationContext, durationMs = 15_000L)
                escalate(context, riskScore, reason, lat, lng)
            }
            GuardianState.setAlerting(false)
            GuardianState.resetVoiceCooldown()
            alertInProgress = false
        }
    }

    private suspend fun escalate(context: Context, riskScore: Double, reason: String, lat: Double?, lng: Double?) {
        val clientUuid = UUID.randomUUID().toString()
        val db = AppDatabase.getInstance(context.applicationContext)

        if (GuardianState.isOnline.value) {
            val ok = runCatching {
                RetrofitClient.api.raiseSos(
                    Session.bearer,
                    SosRequest(client_id = clientUuid, lat = lat, lng = lng, reason = reason, risk_score = riskScore, delivered_via = "network")
                )
            }.isSuccess
            if (ok) {
                db.emergencyAlertDao().insertAlert(
                    LocalEmergencyAlert(
                        clientId = clientUuid,
                        lat = lat,
                        lng = lng,
                        triggerType = reason,
                        riskScore = riskScore.toFloat(),
                        syncStatus = SyncStatus.SYNCED,
                        deliveryNotice = "Delivered to SafeHer Network & Contacts"
                    )
                )
                GuardianState.setEmergencyNotice("Emergency Alert Dispatched")
                return
            }
        }

        // Offline / network failure fallback:
        val notice = "Saved locally — waiting for network"
        GuardianState.setEmergencyNotice(notice)

        db.emergencyAlertDao().insertAlert(
            LocalEmergencyAlert(
                clientId = clientUuid,
                lat = lat,
                lng = lng,
                triggerType = reason,
                riskScore = riskScore.toFloat(),
                syncStatus = SyncStatus.PENDING,
                deliveryNotice = notice
            )
        )
        db.queuedSosDao().insert(
            QueuedSosEntity(
                lat = lat, lng = lng, reason = reason, riskScore = riskScore,
                capturedAtEpochMs = System.currentTimeMillis()
            )
        )

        // Native offline SMS transmission over cellular radio
        SmsFallbackSender(context).broadcastLocation(lat, lng, reason)

        // Schedule WorkManager sync to upload the alert the instant connectivity returns
        SafeHerSyncWorker.enqueueImmediate(context)
    }
}
