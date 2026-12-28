package com.safeher.app.service

import android.content.Context
import android.content.Intent
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.AuthTokenStore
import com.safeher.app.data.ContactSettingsStore

/**
 * Prepares system SMS composer fallback intents for selected emergency contacts.
 *
 * Uses Android's built-in SMS composer (ACTION_SENDTO / smsto:) rather than requiring
 * the restricted SEND_SMS permission, and never claims an SMS was delivered merely
 * because the composer opened.
 */
class SmsFallbackSender(private val context: Context) {

    suspend fun buildComposerIntent(
        lat: Double?,
        lng: Double?,
        reason: String,
        trackingUrl: String? = null,
        timestampEpochMs: Long = System.currentTimeMillis()
    ): Intent? {
        val db = AppDatabase.getInstance(context)
        val contacts = db.contactDao().getSelectedActive()
        if (contacts.isEmpty()) return null

        val settings = ContactSettingsStore.load(context)
        val displayName = AuthTokenStore.loadDisplayName(context)
        val body = EmergencyNotificationFormatter.buildEmergencyMessage(
            displayName = displayName,
            emergencyStatus = reason,
            timestampEpochMs = timestampEpochMs,
            lat = lat,
            lng = lng,
            trackingUrl = trackingUrl,
            shareLocationEnabled = settings.locationSharingEnabled,
            includeLiveTrackingLink = settings.includeLiveTrackingLink
        )
        val numbers = contacts.map { it.dialableNumber() }.filter { it.isNotBlank() }
        if (numbers.isEmpty()) return null

        return Intent(Intent.ACTION_SENDTO, EmergencyNotificationFormatter.buildSmsComposerUri(numbers)).apply {
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
