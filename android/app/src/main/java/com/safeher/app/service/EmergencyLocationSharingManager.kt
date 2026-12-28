package com.safeher.app.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.safeher.app.BuildConfig
import com.safeher.app.data.ContactSettingsStore
import com.safeher.app.data.GuardianState
import com.safeher.app.data.LocationSharingUiState
import com.safeher.app.network.LocationShareStartRequest
import com.safeher.app.network.LocationShareStopRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import com.safeher.app.network.SosResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure JVM-testable policy helpers for real-time emergency location sharing.
 */
object EmergencyLocationSharingPolicy {
    const val DEFAULT_MAX_ACCURACY_M = 150.0f
    const val MIN_INTERVAL_SECONDS = 5
    const val MAX_INTERVAL_SECONDS = 120

    fun isValidCoordinate(lat: Double?, lng: Double?): Boolean {
        if (lat == null || lng == null) return false
        if (lat.isNaN() || lng.isNaN() || lat.isInfinite() || lng.isInfinite()) return false
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return false
        if (kotlin.math.abs(lat) < 1e-6 && kotlin.math.abs(lng) < 1e-6) return false
        return true
    }

    fun isAccuracyAcceptable(accuracyM: Float?, maxAccuracyM: Float = DEFAULT_MAX_ACCURACY_M): Boolean {
        if (accuracyM == null) return true
        if (accuracyM.isNaN() || accuracyM.isInfinite() || accuracyM < 0f) return false
        return accuracyM <= maxAccuracyM
    }

    /**
     * Generates a free Google Maps URL requiring no Google Maps API key.
     */
    fun buildGoogleMapsUrl(lat: Double?, lng: Double?): String? {
        if (!isValidCoordinate(lat, lng)) return null
        return String.format(Locale.US, "https://www.google.com/maps/search/?api=1&query=%.6f,%.6f", lat, lng)
    }

    fun sanitizeIntervalSeconds(intervalSeconds: Int): Int =
        intervalSeconds.coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS)

    fun resolveAbsoluteTrackingUrl(rawUrl: String?, apiBaseUrl: String): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        val base = apiBaseUrl.trimEnd('/')
        val path = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return "$base$path"
    }

    fun shouldAutoStopForServerStatus(status: String?): Boolean {
        return status?.lowercase(Locale.US) in setOf("expired", "revoked", "resolved", "stopped", "not_found")
    }

    fun isSessionExpired(expiresAtEpochMs: Long, nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        return expiresAtEpochMs > 0L && nowEpochMs >= expiresAtEpochMs
    }

    fun formatUtcIso(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMs))
    }

    fun parseUtcIsoToEpochMs(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        val normalized = if (iso.endsWith("Z")) iso else "${iso}Z"
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (p in patterns) {
            val res = runCatching {
                SimpleDateFormat(p, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(normalized)?.time
            }.getOrNull()
            if (res != null) return res
        }
        return 0L
    }
}

data class SharingStartResult(
    val started: Boolean,
    val message: String,
    val state: LocationSharingUiState
)

private val Context.locationSharingDataStore by preferencesDataStore(name = "safeher_location_sharing")

object LocationSharingStore {
    private val KEY_ACTIVE = booleanPreferencesKey("is_active")
    private val KEY_SESSION_PUBLIC_ID = stringPreferencesKey("session_public_id")
    private val KEY_TRACKING_URL = stringPreferencesKey("tracking_url")
    private val KEY_REASON = stringPreferencesKey("reason")
    private val KEY_INTERVAL_SEC = intPreferencesKey("interval_seconds")
    private val KEY_DURATION_MIN = intPreferencesKey("duration_minutes")
    private val KEY_EXPIRES_AT_MS = longPreferencesKey("expires_at_epoch_ms")
    private val KEY_PROVISIONAL_OFFLINE = booleanPreferencesKey("is_provisional_offline")

    suspend fun save(context: Context, state: LocationSharingUiState) {
        context.applicationContext.locationSharingDataStore.edit { prefs ->
            prefs[KEY_ACTIVE] = state.isActive
            if (state.sessionPublicId != null) prefs[KEY_SESSION_PUBLIC_ID] = state.sessionPublicId
            else prefs.remove(KEY_SESSION_PUBLIC_ID)
            if (state.trackingUrl != null) prefs[KEY_TRACKING_URL] = state.trackingUrl
            else prefs.remove(KEY_TRACKING_URL)
            prefs[KEY_REASON] = state.reason
            prefs[KEY_INTERVAL_SEC] = state.intervalSeconds
            prefs[KEY_DURATION_MIN] = state.durationMinutes
            prefs[KEY_EXPIRES_AT_MS] = state.expiresAtEpochMs
            prefs[KEY_PROVISIONAL_OFFLINE] = state.isProvisionalOffline
        }
    }

    suspend fun load(context: Context): LocationSharingUiState? {
        val prefs = context.applicationContext.locationSharingDataStore.data.first()
        val active = prefs[KEY_ACTIVE] ?: false
        if (!active) return null
        val expiresMs = prefs[KEY_EXPIRES_AT_MS] ?: 0L
        if (EmergencyLocationSharingPolicy.isSessionExpired(expiresMs)) {
            clear(context)
            return null
        }
        return LocationSharingUiState(
            isActive = true,
            sessionPublicId = prefs[KEY_SESSION_PUBLIC_ID],
            trackingUrl = prefs[KEY_TRACKING_URL],
            reason = prefs[KEY_REASON] ?: "emergency_sos",
            intervalSeconds = prefs[KEY_INTERVAL_SEC] ?: 10,
            durationMinutes = prefs[KEY_DURATION_MIN] ?: 60,
            expiresAtEpochMs = expiresMs,
            isProvisionalOffline = prefs[KEY_PROVISIONAL_OFFLINE] ?: false,
            lastStatusLabel = if (prefs[KEY_PROVISIONAL_OFFLINE] == true) "ACTIVE_OFFLINE_QUEUE" else "ACTIVE"
        )
    }

    suspend fun clear(context: Context) {
        context.applicationContext.locationSharingDataStore.edit { it.clear() }
    }
}

/**
 * Coordinates lifecycle of real-time emergency location sharing across SOS alerts,
 * user-controlled Start/Stop toggles, foreground location tracking, and offline queueing.
 */
object EmergencyLocationSharingManager {

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isGpsEnabled(context: Context): Boolean {
        val mgr = context.getSystemService(LocationManager::class.java) ?: return false
        return runCatching {
            mgr.isLocationEnabled ||
                mgr.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                mgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
    }

    suspend fun startSharing(
        context: Context,
        reason: String = "manual_live_share",
        sosAlertId: Int? = GuardianState.activeSosAlertId.value,
        durationMinutes: Int = 60,
        intervalSeconds: Int = 10
    ): SharingStartResult {
        val appCtx = context.applicationContext
        val safeInterval = EmergencyLocationSharingPolicy.sanitizeIntervalSeconds(intervalSeconds)

        if (!hasLocationPermission(appCtx)) {
            GuardianState.setLocationProviderStatus("PERMISSION_DENIED")
            val errState = GuardianState.locationSharing.value.copy(
                isActive = false,
                warning = "Location permission denied. Grant location access to share live GPS.",
                lastStatusLabel = "PERMISSION_DENIED"
            )
            GuardianState.updateLocationSharing(errState)
            return SharingStartResult(false, errState.warning ?: "Permission denied", errState)
        }

        val gpsEnabled = isGpsEnabled(appCtx)
        if (!gpsEnabled) {
            GuardianState.setLocationProviderStatus("GPS_DISABLED")
        }

        val loc = GuardianState.lastLocation.value
        val acc = GuardianState.lastLocationAccuracyM.value
        val gmaps = EmergencyLocationSharingPolicy.buildGoogleMapsUrl(loc?.first, loc?.second)
        val fallbackExpiry = System.currentTimeMillis() + durationMinutes * 60_000L

        var sessionPublicId: String? = null
        var trackingUrl: String? = null
        var expiresAtEpochMs = fallbackExpiry
        var provisionalOffline = true
        var warning: String? = if (!gpsEnabled) "Device GPS/Location is turned off — waiting for signal." else null

        if (GuardianState.isOnline.value && !Session.token.isNullOrBlank()) {
            val remote = runCatching {
                RetrofitClient.api.startLocationSharing(
                    Session.bearer,
                    LocationShareStartRequest(
                        sos_alert_id = sosAlertId,
                        duration_minutes = durationMinutes,
                        update_interval_seconds = safeInterval,
                        reason = reason,
                        lat = loc?.first,
                        lng = loc?.second,
                        accuracy_m = acc?.toDouble(),
                        speed_mps = GuardianState.lastLocationSpeedMps.value
                    )
                )
            }
            remote.onSuccess { res ->
                sessionPublicId = res.session_public_id
                trackingUrl = EmergencyLocationSharingPolicy.resolveAbsoluteTrackingUrl(
                    res.tracking_url, BuildConfig.API_BASE_URL
                )
                expiresAtEpochMs = EmergencyLocationSharingPolicy.parseUtcIsoToEpochMs(res.expires_at)
                    .takeIf { it > 0L } ?: fallbackExpiry
                provisionalOffline = false
            }.onFailure { err ->
                warning = "Offline/backend fallback active (${err.message?.take(48) ?: "network unavailable"})"
            }
        } else {
            warning = if (!gpsEnabled) warning else "Offline — GPS updates queued locally until network returns."
        }

        val activeState = LocationSharingUiState(
            isActive = true,
            sessionPublicId = sessionPublicId,
            trackingUrl = trackingUrl,
            googleMapsUrl = gmaps,
            reason = reason,
            intervalSeconds = safeInterval,
            durationMinutes = durationMinutes,
            expiresAtEpochMs = expiresAtEpochMs,
            lastSyncedAtEpochMs = if (provisionalOffline) 0L else System.currentTimeMillis(),
            isProvisionalOffline = provisionalOffline,
            warning = warning,
            lastStatusLabel = if (provisionalOffline) "ACTIVE_OFFLINE_QUEUE" else "ACTIVE"
        )
        GuardianState.updateLocationSharing(activeState)
        LocationSharingStore.save(appCtx, activeState)

        // Ensure foreground LocationTrackingService is running with emergency sharing mode
        val intent = Intent(appCtx, LocationTrackingService::class.java).apply {
            action = LocationTrackingService.ACTION_START_EMERGENCY_SHARING
            putExtra(LocationTrackingService.EXTRA_SHARE_INTERVAL_SECONDS, safeInterval)
        }
        runCatching { appCtx.startForegroundService(intent) }
            .onFailure { runCatching { appCtx.startService(intent) } }

        return SharingStartResult(
            started = true,
            message = warning ?: "Live emergency location sharing active.",
            state = activeState
        )
    }

    suspend fun onSosRaised(
        context: Context,
        reason: String,
        sosResponse: SosResponse?,
        lat: Double?,
        lng: Double?
    ) {
        val appCtx = context.applicationContext
        if (sosResponse != null) {
            GuardianState.setActiveSosAlertId(sosResponse.id)
        }
        val settings = ContactSettingsStore.load(appCtx)
        if (!settings.locationSharingEnabled) return

        val resolvedTrackUrl = EmergencyLocationSharingPolicy.resolveAbsoluteTrackingUrl(
            sosResponse?.tracking_url, BuildConfig.API_BASE_URL
        )
        val gmaps = sosResponse?.google_maps_url
            ?: EmergencyLocationSharingPolicy.buildGoogleMapsUrl(lat, lng)

        if (sosResponse?.tracking_session_id != null) {
            val expiresMs = EmergencyLocationSharingPolicy.parseUtcIsoToEpochMs(sosResponse.tracking_expires_at)
                .takeIf { it > 0L } ?: (System.currentTimeMillis() + 60 * 60_000L)
            val state = LocationSharingUiState(
                isActive = true,
                sessionPublicId = sosResponse.tracking_session_id,
                trackingUrl = resolvedTrackUrl,
                googleMapsUrl = gmaps,
                reason = reason,
                intervalSeconds = 10,
                durationMinutes = 60,
                expiresAtEpochMs = expiresMs,
                lastSyncedAtEpochMs = System.currentTimeMillis(),
                isProvisionalOffline = false,
                warning = if (!isGpsEnabled(appCtx)) "Device GPS/Location is turned off — waiting for signal." else null,
                lastStatusLabel = "ACTIVE"
            )
            GuardianState.updateLocationSharing(state)
            LocationSharingStore.save(appCtx, state)

            val intent = Intent(appCtx, LocationTrackingService::class.java).apply {
                action = LocationTrackingService.ACTION_START_EMERGENCY_SHARING
                putExtra(LocationTrackingService.EXTRA_SHARE_INTERVAL_SECONDS, 10)
            }
            runCatching { appCtx.startForegroundService(intent) }
                .onFailure { runCatching { appCtx.startService(intent) } }
        } else {
            // Backend unreachable or offline SOS -> start local foreground sharing & queue points
            startSharing(appCtx, reason = reason, sosAlertId = sosResponse?.id, durationMinutes = 60, intervalSeconds = 10)
        }
    }

    suspend fun stopSharing(context: Context, resolutionStatus: String = "stopped") {
        val appCtx = context.applicationContext
        val current = GuardianState.locationSharing.value
        if (GuardianState.isOnline.value && !Session.token.isNullOrBlank()) {
            runCatching {
                RetrofitClient.api.stopLocationSharing(
                    Session.bearer,
                    LocationShareStopRequest(
                        session_public_id = current.sessionPublicId,
                        resolution_status = resolutionStatus
                    )
                )
            }
        }
        clearLocalSharingState(appCtx, resolutionStatus.uppercase(Locale.US))
    }

    suspend fun revokeLink(context: Context) {
        val appCtx = context.applicationContext
        val pubId = GuardianState.locationSharing.value.sessionPublicId
        if (!pubId.isNullOrBlank() && GuardianState.isOnline.value && !Session.token.isNullOrBlank()) {
            runCatching {
                RetrofitClient.api.revokeLocationSharingLink(Session.bearer, pubId)
            }
        }
        clearLocalSharingState(appCtx, "REVOKED")
    }

    suspend fun onEmergencyResolved(context: Context, sosAlertId: Int? = GuardianState.activeSosAlertId.value) {
        val appCtx = context.applicationContext
        if (sosAlertId != null && GuardianState.isOnline.value && !Session.token.isNullOrBlank()) {
            runCatching { RetrofitClient.api.resolveSos(Session.bearer, sosAlertId) }
        }
        GuardianState.setActiveSosAlertId(null)
        stopSharing(appCtx, resolutionStatus = "resolved")
    }

    fun checkExpiryAndAutoStop(context: Context): Boolean {
        val current = GuardianState.locationSharing.value
        if (current.isActive && EmergencyLocationSharingPolicy.isSessionExpired(current.expiresAtEpochMs)) {
            clearLocalSharingState(context.applicationContext, "EXPIRED")
            return true
        }
        return false
    }

    suspend fun restoreOrSyncActiveSession(context: Context) {
        val appCtx = context.applicationContext
        val restored = LocationSharingStore.load(appCtx)
        if (restored != null && !GuardianState.locationSharing.value.isActive) {
            GuardianState.updateLocationSharing(restored)
        }
        if (GuardianState.isOnline.value && !Session.token.isNullOrBlank()) {
            val activeState = GuardianState.locationSharing.value
            if (activeState.isActive && activeState.isProvisionalOffline && activeState.sessionPublicId == null) {
                startSharing(
                    context = appCtx,
                    reason = activeState.reason.ifBlank { "offline_emergency_resume" },
                    durationMinutes = activeState.durationMinutes.coerceIn(5, 480),
                    intervalSeconds = activeState.intervalSeconds
                )
                return
            }
            val remote = runCatching { RetrofitClient.api.getActiveLocationSharing(Session.bearer) }.getOrNull()
            if (remote != null) {
                if (remote.active && remote.session != null) {
                    val s = remote.session
                    val existing = GuardianState.locationSharing.value
                    val updated = LocationSharingUiState(
                        isActive = true,
                        sessionPublicId = s.session_public_id,
                        trackingUrl = existing.trackingUrl,
                        googleMapsUrl = s.google_maps_url ?: existing.googleMapsUrl,
                        reason = s.reason,
                        intervalSeconds = s.update_interval_seconds,
                        expiresAtEpochMs = EmergencyLocationSharingPolicy.parseUtcIsoToEpochMs(s.expires_at)
                            .takeIf { it > 0L } ?: existing.expiresAtEpochMs,
                        lastSyncedAtEpochMs = System.currentTimeMillis(),
                        isProvisionalOffline = false,
                        lastStatusLabel = "ACTIVE"
                    )
                    GuardianState.updateLocationSharing(updated)
                    LocationSharingStore.save(appCtx, updated)
                } else if (GuardianState.locationSharing.value.isActive && !GuardianState.locationSharing.value.isProvisionalOffline) {
                    clearLocalSharingState(appCtx, "EXPIRED")
                }
            }
        }
    }

    fun clearLocalSharingState(context: Context, statusLabel: String = "STOPPED") {
        GuardianState.updateLocationSharing(
            LocationSharingUiState(
                isActive = false,
                lastStatusLabel = statusLabel
            )
        )
        ioScope.launch {
            runCatching { LocationSharingStore.clear(context.applicationContext) }
        }
        val stopIntent = Intent(context.applicationContext, LocationTrackingService::class.java).apply {
            action = LocationTrackingService.ACTION_STOP_EMERGENCY_SHARING
        }
        runCatching { context.applicationContext.startService(stopIntent) }
    }
}
