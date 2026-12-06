package com.safeher.app.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import com.google.android.gms.location.*
import com.safeher.app.R
import com.safeher.app.SafeHerApp
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.GuardianState
import com.safeher.app.data.QueuedLocationEntity
import com.safeher.app.network.LocationRequest as SafeHerLocationRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Battery-optimized, adaptive GPS tracking service.
 *
 * Implements context-aware location update intervals:
 * - 2-5 seconds during emergencies, high risk, or route deviations.
 * - 15-30 seconds during active journeys.
 * - 60-180 seconds when stationary / idle or in battery saver mode.
 *
 * Explicitly validates permissions, handles missing GPS / downtime gracefully,
 * and maintains offline durability via Room DB without dropping fixes.
 */
class LocationTrackingService : Service() {

    companion object {
        private const val TAG = "LocationTrackingService"
        const val ACTION_REFRESH_LOCATION = "com.safeher.app.service.ACTION_REFRESH_LOCATION"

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
            // Use native GPS/Network provider as immediate fallback when FusedLocation lags
            val lastFixMs = GuardianState.lastFixEpochMs.value
            if (lastFixMs == 0L || (System.currentTimeMillis() - lastFixMs) >= 8_000L) {
                Log.d(TAG, "Native LocationManager fix: ${location.latitude}, ${location.longitude}")
                GuardianState.updateLastLocation(location.latitude, location.longitude)
                handleFix(location.latitude, location.longitude, location.speed.toDouble())
            }
        }
        @Deprecated("Deprecated in Android API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: run {
                GuardianState.setAssessmentUnavailable("GPS fix lost or pending")
                return
            }
            GuardianState.updateLastLocation(loc.latitude, loc.longitude)
            handleFix(loc.latitude, loc.longitude, loc.speed.toDouble())
        }

        override fun onLocationAvailability(avail: LocationAvailability) {
            if (!avail.isLocationAvailable) {
                Log.w(TAG, "Fused location temporarily unavailable; native listener fallback active")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        nativeLocationManager = getSystemService(LocationManager::class.java)
        networkMonitor = NetworkMonitor(this)
        networkMonitor.start()

        // Whenever connectivity flips back on, flush anything queued while offline.
        scope.launch {
            var wasOnline = true
            GuardianState.isOnline.collect { online ->
                if (online && !wasOnline) scheduleSync()
                wasOnline = online
            }
        }

        // Dynamically adapt location intervals when journey state, risk level, or alert status changes
        scope.launch {
            combine(
                GuardianState.activeJourney,
                GuardianState.riskLevel,
                GuardianState.isAlerting
            ) { _, _, _ -> Unit }.collect {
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
        val notification = NotificationCompat.Builder(this, SafeHerApp.MONITOR_CHANNEL_ID)
            .setContentTitle("SafeHer+ is watching over you")
            .setContentText("Adaptive location safety monitoring active")
            .setSmallIcon(R.drawable.ic_shield)
            .setOngoing(true)
            .build()
        startForeground(1001, notification)

        applyAdaptiveLocationUpdates(force = true)
        requestActiveSingleFix()
        ensureNativeLocationFallback()

        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun requestActiveSingleFix() {
        val hasFine = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            GuardianState.setAssessmentUnavailable("Location permission not granted")
            return
        }

        // First read cached fix if available, then actively request a fresh current fix
        runCatching {
            fusedClient.lastLocation.addOnSuccessListener { loc ->
                if (loc != null) {
                    GuardianState.updateLastLocation(loc.latitude, loc.longitude)
                    handleFix(loc.latitude, loc.longitude, loc.speed.toDouble())
                }
            }
            val priority = if (hasFine) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
            fusedClient.getCurrentLocation(priority, null)
                .addOnSuccessListener { loc ->
                    if (loc != null) {
                        GuardianState.updateLastLocation(loc.latitude, loc.longitude)
                        handleFix(loc.latitude, loc.longitude, loc.speed.toDouble())
                    }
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
                    if (GuardianState.lastLocation.value == null) {
                        GuardianState.updateLastLocation(loc.latitude, loc.longitude)
                        handleFix(loc.latitude, loc.longitude, loc.speed.toDouble())
                    }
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
        val hasFine = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            GuardianState.setAssessmentUnavailable("Location permission denied")
            return
        }

        val powerManager = getSystemService(PowerManager::class.java)
        val isPowerSave = powerManager?.isPowerSaveMode ?: false

        val activeJ = GuardianState.activeJourney.value
        val isDeviated = activeJ?.status?.equals("alerted", ignoreCase = true) == true
        val isAlerting = GuardianState.isAlerting.value
        val riskLevel = GuardianState.riskLevel.value

        val newConfig = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = activeJ != null,
            isRouteDeviated = isDeviated,
            isAlertingOrEmergency = isAlerting,
            riskLevel = riskLevel,
            isPowerSaveMode = isPowerSave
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
            GuardianState.setAssessmentUnavailable("Location permission revoked: ${e.message}")
        }
    }

    private fun handleFix(lat: Double, lng: Double, speedMps: Double) {
        scope.launch {
            val dao = AppDatabase.getInstance(applicationContext).queuedLocationDao()

            if (GuardianState.isOnline.value) {
                val ok = runCatching {
                    RetrofitClient.api.pingLocation(Session.bearer, SafeHerLocationRequest(lat, lng, speedMps))
                }.isSuccess
                if (!ok) {
                    dao.insert(QueuedLocationEntity(lat = lat, lng = lng, capturedAtEpochMs = System.currentTimeMillis()))
                }
            } else {
                dao.insert(QueuedLocationEntity(lat = lat, lng = lng, capturedAtEpochMs = System.currentTimeMillis()))
            }
            GuardianState.setQueuedPoints(dao.count())
        }
    }

    private fun scheduleSync() {
        val request = OneTimeWorkRequestBuilder<LocationSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(applicationContext).enqueue(request)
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
