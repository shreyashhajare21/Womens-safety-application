package com.safeher.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.provider.Settings
import com.safeher.app.data.AuthTokenStore
import com.safeher.app.data.GuardianState
import com.safeher.app.network.RegisterRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import com.safeher.app.sync.SafeHerSyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre

class SafeHerApp : Application() {

    companion object {
        const val CHANNEL_EMERGENCY = "emergency_alerts"
        const val CHANNEL_SAFETY = "safety_alerts"
        const val CHANNEL_JOURNEY = "journey_alerts"
        const val MONITOR_CHANNEL_ID = "background_monitor"
        const val SOS_CHANNEL_ID = CHANNEL_EMERGENCY

        lateinit var wearableProcessor: com.safeher.app.wearable.WearableEventProcessor
            private set
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        // 1. Initialize Open-Source MapLibre Native SDK
        runCatching {
            MapLibre.getInstance(this)
        }

        // 2. Setup Notification Channels
        createNotificationChannels()

        // 3. Initialize Optional Wearable Processor
        wearableProcessor = com.safeher.app.wearable.WearableEventProcessor(this)

        // 4. Schedule WorkManager periodic synchronization
        SafeHerSyncWorker.schedulePeriodic(this)

        // 5. Bootstrap device authentication & restore live sharing session if active
        appScope.launch {
            GuardianState.setUserDisplayName(AuthTokenStore.loadDisplayName(this@SafeHerApp))
            bootstrapDeviceAuth()
            com.safeher.app.service.EmergencyLocationSharingManager.restoreOrSyncActiveSession(this@SafeHerApp)
        }

        // 5. Reactive sync on network return
        appScope.launch {
            var wasOnline = GuardianState.isOnline.value
            GuardianState.isOnline.collect { online ->
                if (online && !wasOnline) {
                    if (Session.token.isNullOrBlank()) {
                        bootstrapDeviceAuth()
                    }
                    com.safeher.app.service.EmergencyLocationSharingManager.restoreOrSyncActiveSession(this@SafeHerApp)
                    SafeHerSyncWorker.enqueueImmediate(this@SafeHerApp)
                    val locReq = androidx.work.OneTimeWorkRequestBuilder<com.safeher.app.service.LocationSyncWorker>()
                        .setConstraints(
                            androidx.work.Constraints.Builder()
                                .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                                .build()
                        )
                        .build()
                    androidx.work.WorkManager.getInstance(this@SafeHerApp).enqueueUniqueWork(
                        "safeher_location_flush",
                        androidx.work.ExistingWorkPolicy.REPLACE,
                        locReq
                    )
                }
                wasOnline = online
            }
        }
    }

    private suspend fun bootstrapDeviceAuth() {
        if (!Session.token.isNullOrBlank()) return
        val stored = AuthTokenStore.load(this)
        if (!stored.isNullOrBlank()) {
            Session.token = stored
            runCatching { RetrofitClient.api.getMe("Bearer $stored") }
                .onSuccess {
                    AuthTokenStore.saveDisplayName(this, it.name)
                    GuardianState.setUserDisplayName(it.name)
                }
            return
        }
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        val email = "device-$deviceId@safeher.local"
        val password = "device-$deviceId"
        runCatching {
            RetrofitClient.api.register(RegisterRequest("SafeHer Device", email, password)).access_token
        }.onSuccess {
            persistSession(it)
        }.onFailure {
            runCatching { RetrofitClient.api.login(email, password).access_token }
                .onSuccess { persistSession(it) }
        }
    }

    private suspend fun persistSession(token: String) {
        Session.token = token
        AuthTokenStore.save(this, token)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)

            // 1. Emergency Channel (High priority, critical SOS alerts)
            val emergencyChannel = NotificationChannel(
                CHANNEL_EMERGENCY,
                "Emergency Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Critical SOS and immediate danger alerts"
                enableVibration(true)
            }

            // 2. Safety Channel (Risk warnings, check-in reminders)
            val safetyChannel = NotificationChannel(
                CHANNEL_SAFETY,
                "Safety Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Elevated safety risk warnings and route alerts"
                enableVibration(true)
            }

            // 3. Journey Channel (Active journey progress and navigation updates)
            val journeyChannel = NotificationChannel(
                CHANNEL_JOURNEY,
                "Journey Tracking",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Active journey progress and waypoint tracking"
            }

            // 4. Background Monitoring (Persistent foreground service)
            val monitorChannel = NotificationChannel(
                MONITOR_CHANNEL_ID,
                "Background Monitoring",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Location and sensor monitoring service status"
            }

            manager.createNotificationChannels(
                listOf(emergencyChannel, safetyChannel, journeyChannel, monitorChannel)
            )
        }
    }
}