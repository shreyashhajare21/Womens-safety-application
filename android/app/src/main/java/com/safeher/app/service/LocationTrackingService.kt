package com.safeher.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import com.google.android.gms.location.*
import com.safeher.app.MainActivity
import com.safeher.app.R
import com.safeher.app.SafeHerApp
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.GuardianState
import com.safeher.app.data.QueuedLocationEntity
import com.safeher.app.network.LocationRequest as SafeHerLocationRequest
import com.safeher.app.network.LocationShareStopRequest
import com.safeher.app.network.LocationShareUpdateRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Battery-optimized, adaptive GPS tracking & Emergency Live Location Sharing foreground service.
 *
 * Implements context-aware location update intervals:
 * - 2s during active SOS/critical emergencies.
 * - Configurable 5-120s (default 10s) when Emergency Live Location Sharing is active.
 * - 15-30s during active journeys.
 * - 90-180s when stationary / idle or in battery saver mode.
 *
 * Continues collecting permitted updates when backgrounded, handles GPS-disabled,
 * denied permissions, poor accuracy fixes, network disconnection, and drains queued fixes on recovery.
 */
class LocationTrackingService : Service() {

    companion object {
        private const val TAG = "LocationTrackingService"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_REFRESH_LOCATION = "com.safeher.app.service.ACTION_REFRESH_LOCATION"
        const val ACTION_START_EMERGENCY_SHARING = "com.safeher.app.service.ACTION_START_EMERGENCY_SHARING"
        const val ACTION_STOP_EMERGENCY_SHARING = "com.safeher.app.service.ACTION_STOP_EMERGENCY_SHARING"
        const val EXTRA_SHARE_INTERVAL_SECONDS = "extra_share_interval_seconds"

        fun requestImmediateRefresh(context: Context) {
            val intent = Intent(context, LocationTrackingService::class.java).apply {
                action = ACTION_REFRESH_LOCATION
            }
            runCatching { context.startForegroundService(intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }
    }

    private lateinit var fusedClient: FusedLocationProviderClient
    private var nativeLocationManager: LocationManager? = null
    private lateinit var networkMonitor: NetworkMonitor
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var activeConfig: MonitoringRuntimeConfig? = null
    @Volatile private var nativeRegistered = false

    private val nativeListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val lastFixMs = GuardianState.lastFixEpochMs.value
            val shareIntervalMs = if (GuardianState.locationSharing.value.isActive) {
                GuardianState.locationSharing.value.intervalSeconds * 1000L
            } else {
                8_000L
            }
            if (lastFixMs == 0L || (System.currentTimeMillis() - lastFixMs) >= shareIntervalMs) {
                processLocationFix(location)
            }
        }

        @Deprecated("Deprecated in Android API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

        override fun onProviderEnabled(provider: String) {
            if (provider == LocationManager.GPS_PROVIDER || provider == LocationManager.NETWORK_PROVIDER) {
                GuardianState.setLocationProviderStatus("OK")
            }
        }

        override fun onProviderDisabled(provider: String) {
            val anyEnabled = EmergencyLocationSharingManager.isGpsEnabled(this@LocationTrackingService)
            if (!anyEnabled) {
                GuardianState.setLocationProviderStatus("GPS_DISABLED")
                val current = GuardianState.locationSharing.value
                if (current.isActive) {
                    GuardianState.updateLocationSharing(
                        current.copy(warning = "Device GPS is disabled. Enable location to resume live sharing.")
                    )
                    updateNotification()
                }
            }
        }
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: run {
                GuardianState.setAssessmentUnavailable("GPS fix lost or pending")
                return
            }
            processLocationFix(loc)
        }

        override fun onLocationAvailability(avail: LocationAvailability) {
            if (!avail.isLocationAvailable) {
                Log.w(TAG, "Fused location temporarily unavailable; native listener fallback active")
                if (!EmergencyLocationSharingManager.isGpsEnabled(this@LocationTrackingService)) {
                    GuardianState.setLocationProviderStatus("GPS_DISABLED")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        nativeLocationManager = getSystemService(LocationManager::class.java)
        networkMonitor = NetworkMonitor(this)
        networkMonitor.start()

        // Flush queued fixes whenever connectivity returns
        scope.launch {
            var wasOnline = true
            GuardianState.isOnline.collect { online ->
                if (online && !wasOnline) scheduleSync()
                wasOnline = online
            }
        }

        // Adapt intervals dynamically for journey/risk/alert/live-sharing changes
        scope.launch {
            combine(
                GuardianState.activeJourney,
                GuardianState.riskLevel,
                GuardianState.isAlerting,
                GuardianState.locationSharing
            ) { _, _, _, share -> share }.collect { share ->
                updateNotification()
                if (share.isActive && EmergencyLocationSharingManager.checkExpiryAndAutoStop(this@LocationTrackingService)) {
                    scope.launch {
                        EmergencyLocationSharingManager.stopSharing(this@LocationTrackingService, "expired")
                    }
                }
                applyAdaptiveLocationUpdates()
            }
        }

        // Safety-net periodic sync for non-urgent bulk telemetry (every 15 min)
        val periodic = PeriodicWorkRequestBuilder<LocationSyncWorker>(15, java.util.concurrent.TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(applicationContext)
            .enqueueUniquePeriodicWork("safeher_location_sync", ExistingPeriodicWorkPolicy.KEEP, periodic)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val hasPerm = EmergencyLocationSharingManager.hasLocationPermission(this)
        val notification = buildForegroundNotification()

        try {
            if (hasPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Foreground location service permission denied: ${e.message}")
            GuardianState.setLocationProviderStatus("PERMISSION_DENIED")
            GuardianState.setAssessmentUnavailable("Location permission required for background tracking")
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP_EMERGENCY_SHARING -> {
                if (GuardianState.locationSharing.value.isActive) {
                    val pubId = GuardianState.locationSharing.value.sessionPublicId
                    GuardianState.updateLocationSharing(
                        com.safeher.app.data.LocationSharingUiState(isActive = false, lastStatusLabel = "STOPPED")
                    )
                    scope.launch {
                        if (GuardianState.isOnline.value && !Session.token.isNullOrBlank()) {
                            runCatching {
                                RetrofitClient.api.stopLocationSharing(
                                    Session.bearer,
                                    LocationShareStopRequest(session_public_id = pubId, resolution_status = "stopped")
                                )
                            }
                        }
                    }
                }
            }
            ACTION_START_EMERGENCY_SHARING -> {
                val requestedSec = intent.getIntExtra(EXTRA_SHARE_INTERVAL_SECONDS, 10)
                val cur = GuardianState.locationSharing.value
                if (!cur.isActive) {
                    GuardianState.updateLocationSharing(
                        cur.copy(
                            isActive = true,
                            intervalSeconds = EmergencyLocationSharingPolicy.sanitizeIntervalSeconds(requestedSec),
                            lastStatusLabel = "ACTIVE"
                        )
                    )
                }
            }
        }

        updateNotification()
        applyAdaptiveLocationUpdates(force = true)
        requestActiveSingleFix()
        ensureNativeLocationFallback()

        return START_STICKY
    }

    private fun buildForegroundNotification(): Notification {
        val shareState = GuardianState.locationSharing.value
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, SafeHerApp.MONITOR_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentIntent(openAppIntent)
            .setOngoing(true)

        if (shareState.isActive) {
            val expTime = if (shareState.expiresAtEpochMs > 0L) {
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(shareState.expiresAtEpochMs))
            } else "--"
            val statusSub = shareState.warning
                ?: "Updating every ${shareState.intervalSeconds}s · Auto-stops at $expTime"
            val stopIntent = PendingIntent.getService(
                this,
                1002,
                Intent(this, LocationTrackingService::class.java).apply { action = ACTION_STOP_EMERGENCY_SHARING },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder
                .setContentTitle("🔴 Live Emergency Location Sharing Active")
                .setContentText(statusSub)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(0, "Stop Sharing", stopIntent)
        } else {
            builder
                .setContentTitle("SafeHer+ is watching over you")
                .setContentText("Adaptive location safety monitoring active")
        }
        return builder.build()
    }

    private fun updateNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildForegroundNotification())
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestActiveSingleFix() {
        if (!EmergencyLocationSharingManager.hasLocationPermission(this)) {
            GuardianState.setLocationProviderStatus("PERMISSION_DENIED")
            GuardianState.setAssessmentUnavailable("Location permission not granted")
            return
        }
        if (!EmergencyLocationSharingManager.isGpsEnabled(this)) {
            GuardianState.setLocationProviderStatus("GPS_DISABLED")
        }

        val hasFine = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        runCatching {
            fusedClient.lastLocation.addOnSuccessListener { loc ->
                if (loc != null) processLocationFix(loc)
            }
            val priority = if (hasFine) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
            fusedClient.getCurrentLocation(priority, null)
                .addOnSuccessListener { loc ->
                    if (loc != null) processLocationFix(loc)
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "getCurrentLocation failed: ${e.message}")
                }
        }.onFailure {
            GuardianState.setAssessmentUnavailable("Location permission not granted")
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureNativeLocationFallback() {
        if (nativeRegistered) return
        val mgr = nativeLocationManager ?: return
        val hasFine = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return

        runCatching {
            if (hasFine && mgr.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                mgr.requestLocationUpdates(LocationManager.GPS_PROVIDER, 10_000L, 5f, nativeListener, mainLooper)
                mgr.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { loc ->
                    if (GuardianState.lastLocation.value == null) processLocationFix(loc)
                }
                nativeRegistered = true
            }
            if (mgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                mgr.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 15_000L, 10f, nativeListener, mainLooper)
                nativeRegistered = true
            }
        }.onFailure { e ->
            Log.w(TAG, "Native LocationManager registration failed: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun applyAdaptiveLocationUpdates(force: Boolean = false) {
        if (!EmergencyLocationSharingManager.hasLocationPermission(this)) {
            GuardianState.setLocationProviderStatus("PERMISSION_DENIED")
            GuardianState.setAssessmentUnavailable("Location permission denied")
            return
        }

        val powerManager = getSystemService(PowerManager::class.java)
        val isPowerSave = powerManager?.isPowerSaveMode ?: false
        val activeJ = GuardianState.activeJourney.value
        val isDeviated = activeJ?.status?.equals("alerted", ignoreCase = true) == true
        val isAlerting = GuardianState.isAlerting.value
        val riskLevel = GuardianState.riskLevel.value
        val shareState = GuardianState.locationSharing.value

        val newConfig = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = activeJ != null,
            isRouteDeviated = isDeviated,
            isAlertingOrEmergency = isAlerting,
            riskLevel = riskLevel,
            isPowerSaveMode = isPowerSave,
            isLiveSharingActive = shareState.isActive,
            liveSharingIntervalMs = shareState.intervalSeconds * 1000L
        )

        if (!force && activeConfig?.locationIntervalMs == newConfig.locationIntervalMs &&
            activeConfig?.locationPriority == newConfig.locationPriority
        ) {
            return
        }

        activeConfig = newConfig

        val request = LocationRequest.Builder(newConfig.locationPriority, newConfig.locationIntervalMs)
            .setMinUpdateIntervalMillis(newConfig.minUpdateIntervalMs)
            .build()

        try {
            fusedClient.removeLocationUpdates(locationCallback)
            fusedClient.requestLocationUpdates(request, locationCallback, mainLooper)
        } catch (e: SecurityException) {
            GuardianState.setLocationProviderStatus("PERMISSION_DENIED")
            GuardianState.setAssessmentUnavailable("Location permission revoked: ${e.message}")
        }
    }

    private fun processLocationFix(location: Location) {
        val lat = location.latitude
        val lng = location.longitude
        if (!EmergencyLocationSharingPolicy.isValidCoordinate(lat, lng)) {
            Log.w(TAG, "Ignoring invalid GPS coordinate fix ($lat, $lng)")
            return
        }
        val accuracyM: Float? = if (location.hasAccuracy()) location.accuracy else null
        val speedMps = location.speed.toDouble()
        val fixMs = if (location.time > 0L) location.time else System.currentTimeMillis()

        val shareState = GuardianState.locationSharing.value
        if (!EmergencyLocationSharingPolicy.isAccuracyAcceptable(accuracyM)) {
            GuardianState.setLocationProviderStatus("POOR_ACCURACY")
            if (shareState.isActive) {
                GuardianState.updateLocationSharing(
                    shareState.copy(
                        warning = "GPS fix accuracy too low (±${accuracyM?.toInt() ?: 0}m) — waiting for clearer signal"
                    )
                )
            }
            return
        }

        GuardianState.updateLastLocation(lat, lng, accuracyM, speedMps, fixMs)
        if (shareState.isActive) {
            GuardianState.updateLocationSharing(
                shareState.copy(
                    googleMapsUrl = EmergencyLocationSharingPolicy.buildGoogleMapsUrl(lat, lng),
                    warning = null
                )
            )
        }
        handleFix(lat, lng, accuracyM, speedMps, fixMs)
    }

    private fun handleFix(
        lat: Double,
        lng: Double,
        accuracyM: Float?,
        speedMps: Double,
        fixEpochMs: Long
    ) {
        scope.launch {
            val dao = AppDatabase.getInstance(applicationContext).queuedLocationDao()
            val shareState = GuardianState.locationSharing.value
            val clientUuid = UUID.randomUUID().toString()
            val isoTs = EmergencyLocationSharingPolicy.formatUtcIso(fixEpochMs)

            if (shareState.isActive && EmergencyLocationSharingManager.checkExpiryAndAutoStop(this@LocationTrackingService)) {
                EmergencyLocationSharingManager.stopSharing(this@LocationTrackingService, "expired")
            }

            val currentShare = GuardianState.locationSharing.value
            if (currentShare.isActive) {
                if (GuardianState.isOnline.value && !Session.token.isNullOrBlank()) {
                    val shareRes = runCatching {
                        RetrofitClient.api.updateSharedLocation(
                            Session.bearer,
                            LocationShareUpdateRequest(
                                session_public_id = currentShare.sessionPublicId,
                                client_id = clientUuid,
                                lat = lat,
                                lng = lng,
                                accuracy_m = accuracyM?.toDouble(),
                                speed_mps = speedMps,
                                was_offline = false,
                                timestamp = isoTs
                            )
                        )
                    }
                    val resp = shareRes.getOrNull()
                    if (resp != null) {
                        if (!resp.session_active && EmergencyLocationSharingPolicy.shouldAutoStopForServerStatus(resp.status)) {
                            EmergencyLocationSharingManager.clearLocalSharingState(
                                this@LocationTrackingService,
                                resp.status.uppercase(Locale.US)
                            )
                            return@launch
                        }
                        GuardianState.updateLocationSharing(
                            currentShare.copy(
                                lastSyncedAtEpochMs = System.currentTimeMillis(),
                                isProvisionalOffline = false,
                                googleMapsUrl = resp.google_maps_url
                                    ?: EmergencyLocationSharingPolicy.buildGoogleMapsUrl(lat, lng),
                                warning = resp.warning,
                                lastStatusLabel = "ACTIVE"
                            )
                        )
                        GuardianState.setQueuedPoints(dao.count())
                        return@launch
                    }
                }

                // Offline or backend failure while live sharing -> queue fix locally & schedule sync
                dao.insert(
                    QueuedLocationEntity(
                        lat = lat,
                        lng = lng,
                        capturedAtEpochMs = fixEpochMs,
                        accuracyM = accuracyM,
                        speedMps = speedMps,
                        clientId = clientUuid,
                        sharingSessionId = currentShare.sessionPublicId
                    )
                )
                GuardianState.updateLocationSharing(
                    currentShare.copy(
                        isProvisionalOffline = true,
                        warning = "Network/backend unavailable — queuing updates offline",
                        lastStatusLabel = "ACTIVE_OFFLINE_QUEUE"
                    )
                )
                GuardianState.setQueuedPoints(dao.count())
                scheduleSync()
                return@launch
            }

            if (GuardianState.isOnline.value && !Session.token.isNullOrBlank()) {
                val ok = runCatching {
                    RetrofitClient.api.pingLocation(
                        Session.bearer,
                        SafeHerLocationRequest(
                            lat = lat,
                            lng = lng,
                            speed_mps = speedMps,
                            timestamp = isoTs,
                            client_id = clientUuid,
                            accuracy_m = accuracyM?.toDouble()
                        )
                    )
                }.isSuccess
                if (!ok) {
                    dao.insert(
                        QueuedLocationEntity(
                            lat = lat,
                            lng = lng,
                            capturedAtEpochMs = fixEpochMs,
                            accuracyM = accuracyM,
                            speedMps = speedMps,
                            clientId = clientUuid
                        )
                    )
                }
            } else {
                dao.insert(
                    QueuedLocationEntity(
                        lat = lat,
                        lng = lng,
                        capturedAtEpochMs = fixEpochMs,
                        accuracyM = accuracyM,
                        speedMps = speedMps,
                        clientId = clientUuid
                    )
                )
            }
            GuardianState.setQueuedPoints(dao.count())
        }
    }

    private fun scheduleSync() {
        val request = OneTimeWorkRequestBuilder<LocationSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            "safeher_location_flush",
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    override fun onDestroy() {
        fusedClient.removeLocationUpdates(locationCallback)
        if (nativeRegistered) {
            runCatching { nativeLocationManager?.removeUpdates(nativeListener) }
            nativeRegistered = false
        }
        networkMonitor.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
