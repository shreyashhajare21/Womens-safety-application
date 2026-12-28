package com.safeher.app.service

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.safeher.app.R
import com.safeher.app.SafeHerApp
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.ContactSettingsStore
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
        GuardianState.markCallingCancelled("Emergency countdown cancelled after confirmation")
        alertInProgress = false
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(2001)
            context.getSystemService(NotificationManager::class.java)?.cancel(2002)
            context.getSystemService(NotificationManager::class.java)?.cancel(2003)
        }
        scope.launch {
            if (GuardianState.locationSharing.value.isActive) {
                EmergencyLocationSharingManager.onEmergencyResolved(context)
            }
        }
    }

    /** Resolves an active SOS emergency and automatically stops live location sharing. */
    fun resolveEmergency(context: Context) {
        AlarmSirenPlayer.stop()
        GuardianState.setAlerting(false)
        GuardianState.setEmergencyNotice("Emergency Resolved — SafeHer Shield Active")
        GuardianState.markCallingCancelled("Emergency resolved by user")
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(2002)
            context.getSystemService(NotificationManager::class.java)?.cancel(2003)
        }
        scope.launch {
            EmergencyLocationSharingManager.onEmergencyResolved(context)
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

        // Open MainActivity with confirmation prompt so notification taps cannot accidentally cancel SOS
        val reviewCancelIntent = Intent(context, com.safeher.app.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("EXTRA_INITIAL_TAB", 0)
            putExtra("EXTRA_REQUEST_CANCEL_REVIEW", true)
        }
        val cancelPending = PendingIntent.getActivity(
            context, 0, reviewCancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, SafeHerApp.SOS_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("Alerting your contacts in 15s — tap to review or confirm cancellation")
            .setSmallIcon(R.drawable.ic_shield)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentIntent(cancelPending)
            .addAction(0, "Review / Cancel SOS", cancelPending)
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

    private fun resolveLatestAvailableLocation(
        context: Context,
        lat: Double?,
        lng: Double?
    ): Pair<Double, Double>? {
        if (lat != null && lng != null && EmergencyLocationSharingPolicy.isValidCoordinate(lat, lng)) {
            return lat to lng
        }
        GuardianState.lastLocation.value?.let { (curLat, curLng) ->
            if (EmergencyLocationSharingPolicy.isValidCoordinate(curLat, curLng)) {
                return curLat to curLng
            }
        }
        if (!EmergencyLocationSharingManager.hasLocationPermission(context)) return null
        val mgr = context.getSystemService(android.location.LocationManager::class.java) ?: return null
        val gpsLoc = runCatching { mgr.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER) }.getOrNull()
        val netLoc = runCatching { mgr.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER) }.getOrNull()
        val best = listOfNotNull(gpsLoc, netLoc).maxByOrNull { it.time } ?: return null
        return if (EmergencyLocationSharingPolicy.isValidCoordinate(best.latitude, best.longitude)) {
            GuardianState.updateLastLocation(
                best.latitude,
                best.longitude,
                if (best.hasAccuracy()) best.accuracy else null,
                best.speed.toDouble(),
                if (best.time > 0L) best.time else System.currentTimeMillis()
            )
            best.latitude to best.longitude
        } else {
            null
        }
    }

    private suspend fun escalate(context: Context, riskScore: Double, reason: String, lat: Double?, lng: Double?) {
        val clientUuid = UUID.randomUUID().toString()
        val nowMs = System.currentTimeMillis()
        val appCtx = context.applicationContext
        val db = AppDatabase.getInstance(appCtx)
        val effectiveLoc = resolveLatestAvailableLocation(appCtx, lat, lng)
        val effLat = effectiveLoc?.first
        val effLng = effectiveLoc?.second

        val selectedContacts = db.contactDao().getSelectedActive()
        val settings = ContactSettingsStore.load(appCtx)
        val displayName = com.safeher.app.data.AuthTokenStore.loadDisplayName(appCtx)
        val activeTrackingUrl = GuardianState.locationSharing.value.trackingUrl

        val initialMessage = EmergencyNotificationFormatter.buildEmergencyMessage(
            displayName = displayName,
            emergencyStatus = reason,
            timestampEpochMs = nowMs,
            lat = effLat,
            lng = effLng,
            trackingUrl = activeTrackingUrl,
            shareLocationEnabled = settings.locationSharingEnabled,
            includeLiveTrackingLink = settings.includeLiveTrackingLink
        )
        val initialGmaps = if (settings.locationSharingEnabled) {
            EmergencyLocationSharingPolicy.buildGoogleMapsUrl(effLat, effLng)
        } else null

        GuardianState.setEmergencyDelivery(
            com.safeher.app.data.EmergencyDeliverySnapshot(
                alertClientId = clientUuid,
                reason = reason,
                timestampEpochMs = nowMs,
                formattedMessage = initialMessage,
                googleMapsUrl = initialGmaps,
                trackingUrl = activeTrackingUrl,
                networkState = com.safeher.app.data.NetworkDeliveryState.PENDING,
                networkDetail = "Submitting SOS to SafeHer backend...",
                contacts = EmergencyNotificationFormatter.toInitialDeliveryRecords(selectedContacts)
            )
        )

        if (GuardianState.isOnline.value) {
            val sosResp = runCatching {
                RetrofitClient.api.raiseSos(
                    Session.bearer,
                    SosRequest(
                        client_id = clientUuid,
                        lat = effLat,
                        lng = effLng,
                        reason = reason,
                        risk_score = riskScore,
                        delivered_via = "network"
                    )
                )
            }.getOrNull()
            if (sosResp != null) {
                EmergencyLocationSharingManager.onSosRaised(appCtx, reason, sosResp, effLat, effLng)
                val finalTrackUrl = GuardianState.locationSharing.value.trackingUrl ?: activeTrackingUrl
                val updatedMsg = EmergencyNotificationFormatter.buildEmergencyMessage(
                    displayName = displayName,
                    emergencyStatus = reason,
                    timestampEpochMs = nowMs,
                    lat = effLat,
                    lng = effLng,
                    trackingUrl = finalTrackUrl,
                    shareLocationEnabled = settings.locationSharingEnabled,
                    includeLiveTrackingLink = settings.includeLiveTrackingLink
                )
                val (netState, netDetail) = EmergencyNotificationFormatter.classifyBackendNetworkResult(
                    status = sosResp.network_delivery_status,
                    verified = sosResp.network_delivery_verified,
                    dispatchAttempts = sosResp.network_dispatch_attempts
                )
                GuardianState.updateNetworkDeliveryStatus(
                    networkState = netState,
                    detail = netDetail,
                    remoteAlertId = sosResp.id,
                    updatedMessage = updatedMsg,
                    updatedTrackingUrl = finalTrackUrl,
                    updatedGoogleMapsUrl = sosResp.google_maps_url ?: initialGmaps
                )

                db.emergencyAlertDao().insertAlert(
                    LocalEmergencyAlert(
                        clientId = clientUuid,
                        lat = effLat,
                        lng = effLng,
                        triggerType = reason,
                        riskScore = riskScore.toFloat(),
                        syncStatus = SyncStatus.SYNCED,
                        deliveryNotice = netDetail
                    )
                )
                GuardianState.setEmergencyNotice("SOS Recorded — Open SMS/WhatsApp below to confirm contact delivery")
                postFallbackComposerNotification(appCtx, effLat, effLng, reason, finalTrackUrl, nowMs)
                maybeTriggerEmergencyCall(appCtx)
                return
            }
        }

        // Offline / network failure fallback:
        val offlineDetail = "Network unavailable — SOS queued with idempotent ID for automatic retry"
        GuardianState.setEmergencyNotice("Offline SOS Queued — Open SMS Composer to alert contacts")
        GuardianState.updateNetworkDeliveryStatus(
            networkState = com.safeher.app.data.NetworkDeliveryState.QUEUED_OFFLINE_RETRY_PENDING,
            detail = offlineDetail
        )

        db.emergencyAlertDao().insertAlert(
            LocalEmergencyAlert(
                clientId = clientUuid,
                lat = effLat,
                lng = effLng,
                triggerType = reason,
                riskScore = riskScore.toFloat(),
                syncStatus = SyncStatus.PENDING,
                deliveryNotice = offlineDetail
            )
        )
        db.queuedSosDao().insert(
            QueuedSosEntity(
                lat = effLat, lng = effLng, reason = reason, riskScore = riskScore,
                capturedAtEpochMs = nowMs
            )
        )

        EmergencyLocationSharingManager.onSosRaised(appCtx, reason, null, effLat, effLng)
        postFallbackComposerNotification(appCtx, effLat, effLng, reason, activeTrackingUrl, nowMs)
        maybeTriggerEmergencyCall(appCtx)

        // Schedule WorkManager sync to upload the alert the instant connectivity returns
        SafeHerSyncWorker.enqueueImmediate(appCtx)
    }

    private suspend fun postFallbackComposerNotification(
        context: Context,
        lat: Double?,
        lng: Double?,
        reason: String,
        trackingUrl: String?,
        timestampEpochMs: Long
    ) {
        val smsIntent = SmsFallbackSender(context).buildComposerIntent(
            lat = lat,
            lng = lng,
            reason = reason,
            trackingUrl = trackingUrl,
            timestampEpochMs = timestampEpochMs
        ) ?: return

        val smsPending = PendingIntent.getActivity(
            context,
            2009,
            smsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, SafeHerApp.SOS_CHANNEL_ID)
            .setContentTitle("💬 Send Emergency SMS to Contacts")
            .setContentText("Tap to review and send location alert in your SMS app (requires confirmation)")
            .setSmallIcon(R.drawable.ic_shield)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentIntent(smsPending)
            .addAction(0, "Open SMS Composer", smsPending)
            .setAutoCancel(true)
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.notify(2002, notification)
        }
    }

    /** Retries a failed or unverified network SOS notification safely without duplicating the SOS alert. */
    fun retryFailedNetworkNotification(context: Context) {
        scope.launch {
            val snap = GuardianState.emergencyDelivery.value ?: return@launch
            val appCtx = context.applicationContext
            if (snap.remoteAlertId != null) {
                val res = runCatching {
                    RetrofitClient.api.retrySosNotification(Session.bearer, snap.remoteAlertId)
                }.getOrNull()
                if (res != null) {
                    val (netState, detail) = EmergencyNotificationFormatter.classifyBackendNetworkResult(
                        status = res.network_delivery_status,
                        verified = res.network_delivery_verified,
                        dispatchAttempts = res.network_dispatch_attempts
                    )
                    GuardianState.updateNetworkDeliveryStatus(
                        networkState = netState,
                        detail = if (res.already_dispatched) res.detail else detail,
                        incrementRetry = true
                    )
                } else {
                    GuardianState.updateNetworkDeliveryStatus(
                        networkState = com.safeher.app.data.NetworkDeliveryState.FAILED_RETRY_NEEDED,
                        detail = "Retry failed — server still unreachable (idempotent alert preserved)",
                        incrementRetry = true
                    )
                }
            } else {
                val loc = GuardianState.lastLocation.value
                val sosResp = runCatching {
                    RetrofitClient.api.raiseSos(
                        Session.bearer,
                        SosRequest(
                            client_id = snap.alertClientId,
                            lat = loc?.first,
                            lng = loc?.second,
                            reason = snap.reason,
                            risk_score = 1.0,
                            delivered_via = "network"
                        )
                    )
                }.getOrNull()
                if (sosResp != null) {
                    val (netState, detail) = EmergencyNotificationFormatter.classifyBackendNetworkResult(
                        status = sosResp.network_delivery_status,
                        verified = sosResp.network_delivery_verified,
                        dispatchAttempts = sosResp.network_dispatch_attempts
                    )
                    GuardianState.updateNetworkDeliveryStatus(
                        networkState = netState,
                        detail = detail,
                        remoteAlertId = sosResp.id,
                        incrementRetry = true,
                        updatedTrackingUrl = EmergencyLocationSharingPolicy.resolveAbsoluteTrackingUrl(
                            sosResp.tracking_url, com.safeher.app.BuildConfig.API_BASE_URL
                        )
                    )
                    AppDatabase.getInstance(appCtx).emergencyAlertDao().updateAlertsSyncStatus(
                        listOf(snap.alertClientId), SyncStatus.SYNCED, detail
                    )
                } else {
                    GuardianState.updateNetworkDeliveryStatus(
                        networkState = com.safeher.app.data.NetworkDeliveryState.FAILED_RETRY_NEEDED,
                        detail = "Network retry failed — queued for WorkManager sync",
                        incrementRetry = true
                    )
                }
            }
        }
    }

    /** Places an actionable dialer notification instead of silently placing an automated ACTION_CALL. */
    private suspend fun maybeTriggerEmergencyCall(context: Context) {
        val settings = ContactSettingsStore.load(context)
        val session = EmergencyCallController.prepareCallingSession(
            context = context,
            triggerReason = GuardianState.emergencyDelivery.value?.reason ?: "sos",
            emergencyStatus = "ACTIVE_SOS",
            isSafeTestMode = false
        )
        if (!settings.emergencyCallingEnabled) return

        val primary = session.currentCandidate ?: return
        val readiness = EmergencyCallPolicy.evaluateDialReadiness(
            hasTelephonyHardware = session.hasTelephonyHardware,
            hasSimCard = session.hasSimCard,
            isAirplaneMode = session.isAirplaneMode,
            rawPhoneNumber = primary.normalizedPhone,
            isSafeTestMode = false
        )
        if (!readiness.canOpenDialer) {
            GuardianState.updateCallingCandidateStatus(
                primary.contactId,
                readiness.blockingStatus ?: com.safeher.app.data.EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE,
                readiness.reason
            )
            return
        }

        // Open ACTION_DIAL through a user-initiated notification action (never silent ACTION_CALL)
        val dialPending = PendingIntent.getActivity(
            context,
            2010,
            EmergencyCallController.buildDialerIntent(primary.normalizedPhone),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val callNotification = NotificationCompat.Builder(context, SafeHerApp.SOS_CHANNEL_ID)
            .setContentTitle("📞 Call Primary Contact: ${primary.name} (P${primary.priority})")
            .setContentText("Tap to open device dialer (${primary.normalizedPhone}) — user confirmation required")
            .setSmallIcon(R.drawable.ic_shield)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentIntent(dialPending)
            .addAction(0, "Open Dialer", dialPending)
            .setAutoCancel(true)
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.notify(2003, callNotification)
        }
    }
}
