package com.safeher.app.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import com.safeher.app.data.AppDatabase
import kotlinx.coroutines.flow.first

/**
 * Sends her live location as a plain SMS directly to each emergency
 * contact's phone number. This is the answer to "track her live location
 * even with no network": SMS travels over the cellular *voice/signaling*
 * channel, not mobile data, so it keeps working in poor-data areas, on
 * exhausted data plans, or when data is deliberately/accidentally
 * disabled — as long as there's any cell signal at all.
 *
 * This is a fallback path only. Whenever [com.safeher.app.data.GuardianState.isOnline]
 * is true, the app uses the normal Retrofit API (see LocationTrackingService
 * / SensorMonitorService) instead, which is richer (live map, contact
 * acknowledgements, server-side history).
 */
class SmsFallbackSender(private val context: Context) {

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /** Sends the current fix to every saved emergency contact via SMS.
     *  Coordinates may be null (e.g. a voice trigger fired before any GPS
     *  fix arrived) — the alert still goes out, just without a map link. */
    suspend fun broadcastLocation(lat: Double?, lng: Double?, reason: String) {
        if (!hasPermission()) return

        val contacts = AppDatabase.getInstance(context).contactDao().observeAll().first()
        if (contacts.isEmpty()) return

        val locationPart = if (lat != null && lng != null)
            "location -> https://www.openstreetmap.org/?mlat=$lat&mlon=$lng#map=16/$lat/$lng"
        else "location unavailable yet"
        val body = "SafeHer+ ALERT ($reason): $locationPart"

        val smsManager = context.getSystemService(SmsManager::class.java)
        contacts.forEach { contact ->
            runCatching {
                smsManager.sendTextMessage(contact.phone, null, body, null, null)
            }
        }
    }
}
