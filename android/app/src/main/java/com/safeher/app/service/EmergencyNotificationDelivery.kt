package com.safeher.app.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.safeher.app.data.ContactDeliveryChannelStatus
import com.safeher.app.data.ContactDeliveryRecord
import com.safeher.app.data.ContactEntity
import com.safeher.app.data.GuardianState
import com.safeher.app.data.NetworkDeliveryState
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure JVM-testable emergency notification message builder & free Android intent helpers.
 * - Uses system SMS composer (ACTION_SENDTO / smsto:) without restricted SEND_SMS permission.
 * - Never assumes an SMS or external share was sent just because the composer/app opened.
 */
object EmergencyNotificationFormatter {

    fun formatTimestamp(epochMs: Long): String {
        val utc = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return utc.format(Date(epochMs))
    }

    fun buildEmergencyMessage(
        displayName: String?,
        emergencyStatus: String,
        timestampEpochMs: Long,
        lat: Double?,
        lng: Double?,
        trackingUrl: String? = null,
        shareLocationEnabled: Boolean = true,
        includeLiveTrackingLink: Boolean = true
    ): String {
        val cleanName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: "SafeHer+ User"
        val cleanStatus = emergencyStatus.trim().takeIf { it.isNotEmpty() } ?: "ACTIVE EMERGENCY SOS"
        val tsLabel = formatTimestamp(timestampEpochMs)

        val gmapsUrl = if (shareLocationEnabled) {
            EmergencyLocationSharingPolicy.buildGoogleMapsUrl(lat, lng)
        } else null

        val lines = mutableListOf(
            "EMERGENCY SOS - $cleanName",
            "Status: $cleanStatus",
            "Time: $tsLabel"
        )

        if (!shareLocationEnabled) {
            lines.add("Location: Sharing disabled in user settings")
        } else if (gmapsUrl != null) {
            lines.add("Google Maps: $gmapsUrl")
        } else {
            lines.add("Location: GPS coordinates currently unavailable")
        }

        val cleanTrack = trackingUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (shareLocationEnabled && includeLiveTrackingLink && cleanTrack != null) {
            lines.add("Live Tracking Link: $cleanTrack")
        }

        return lines.joinToString("\n")
    }

    fun buildSmsComposerUriString(phoneNumbers: List<String>): String {
        val clean = phoneNumbers.map { it.trim() }.filter { it.isNotEmpty() }
        return "smsto:${clean.joinToString(";")}"
    }

    fun buildSmsComposerUri(phoneNumbers: List<String>): Uri =
        Uri.parse(buildSmsComposerUriString(phoneNumbers))

    fun buildWhatsAppUriString(phoneNumber: String, message: String): String {
        val digitsOnly = phoneNumber.filter { it.isDigit() }
        val encoded = URLEncoder.encode(message, "UTF-8")
        return if (digitsOnly.isNotEmpty()) {
            "https://wa.me/$digitsOnly?text=$encoded"
        } else {
            "https://wa.me/?text=$encoded"
        }
    }

    fun buildWhatsAppUri(phoneNumber: String, message: String): Uri =
        Uri.parse(buildWhatsAppUriString(phoneNumber, message))

    fun toInitialDeliveryRecords(contacts: List<ContactEntity>): List<ContactDeliveryRecord> {
        return contacts.map { c ->
            ContactDeliveryRecord(
                contactId = c.id,
                name = c.name,
                phoneNumber = c.dialableNumber(),
                relationship = c.relationship,
                priority = c.priority,
                channelStatus = ContactDeliveryChannelStatus.READY_FOR_USER_ACTION,
                statusDetail = "Ready — open SMS composer or share app to send"
            )
        }
    }

    fun classifyBackendNetworkResult(
        status: String?,
        verified: Boolean,
        dispatchAttempts: Int
    ): Pair<NetworkDeliveryState, String> {
        return when {
            verified && status == "fcm_accepted" ->
                NetworkDeliveryState.SENT_FCM_ACCEPTED to
                    "Network alert recorded and push accepted by FCM (attempt #$dispatchAttempts)"
            status == "simulated_mock_unverified" ->
                NetworkDeliveryState.RECORDED_SIMULATED_UNVERIFIED to
                    "Recorded on SafeHer server (FCM running in simulated/mock mode — contact receipt unverified)"
            status == "no_devices_registered" ->
                NetworkDeliveryState.RECORDED_SIMULATED_UNVERIFIED to
                    "Recorded on SafeHer server (no guardian push tokens registered — use SMS/WhatsApp below)"
            status == "failed" ->
                NetworkDeliveryState.FAILED_RETRY_NEEDED to
                    "Server push dispatch failed — tap Retry or notify contacts via SMS/WhatsApp"
            else ->
                NetworkDeliveryState.RECORDED_SIMULATED_UNVERIFIED to
                    "Recorded on SafeHer server ($status — unverified end-device delivery)"
        }
    }
}

/**
 * Coordinates policy-compliant Android sharing intents (System SMS composer, WhatsApp, ShareSheet).
 * Does not require SEND_SMS and does not mark unverified handoffs as delivered.
 */
object EmergencyNotificationDelivery {

    fun openSystemSmsComposer(
        context: Context,
        phoneNumbers: List<String>,
        message: String,
        singleContactId: Int? = null
    ): Boolean {
        if (phoneNumbers.isEmpty()) return false
        val intent = Intent(Intent.ACTION_SENDTO, EmergencyNotificationFormatter.buildSmsComposerUri(phoneNumbers)).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)

        if (launched) {
            val note = "SMS composer opened — press Send in Messages app (delivery unverified)"
            if (singleContactId != null) {
                GuardianState.updateContactDeliveryStatus(
                    singleContactId,
                    ContactDeliveryChannelStatus.SMS_COMPOSER_OPENED_UNVERIFIED,
                    note
                )
            } else {
                GuardianState.updateAllPendingContactsDeliveryStatus(
                    ContactDeliveryChannelStatus.SMS_COMPOSER_OPENED_UNVERIFIED,
                    note
                )
            }
        }
        return launched
    }

    fun openWhatsAppOrShare(
        context: Context,
        contact: ContactEntity?,
        phoneNumber: String?,
        contactId: Int?,
        message: String
    ): Boolean {
        val pm = context.packageManager
        val hasWhatsApp = listOf("com.whatsapp", "com.whatsapp.w4b").any { pkg ->
            runCatching { pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0)) }.isSuccess ||
                runCatching { @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0) }.isSuccess
        }

        val launchedWhatsApp = if (hasWhatsApp && !phoneNumber.isNullOrBlank()) {
            val waIntent = Intent(
                Intent.ACTION_VIEW,
                EmergencyNotificationFormatter.buildWhatsAppUri(phoneNumber, message)
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(waIntent); true }.getOrDefault(false)
        } else if (hasWhatsApp) {
            val waSend = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                `package` = "com.whatsapp"
                putExtra(Intent.EXTRA_TEXT, message)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(waSend); true }.getOrDefault(false)
        } else {
            false
        }

        if (launchedWhatsApp) {
            val note = "WhatsApp opened — send manually (delivery unverified)"
            if (contactId != null) {
                GuardianState.updateContactDeliveryStatus(
                    contactId,
                    ContactDeliveryChannelStatus.WHATSAPP_OPENED_UNVERIFIED,
                    note
                )
            } else {
                GuardianState.updateAllPendingContactsDeliveryStatus(
                    ContactDeliveryChannelStatus.WHATSAPP_OPENED_UNVERIFIED,
                    note
                )
            }
            return true
        }

        return openGenericShareChooser(context, message, contactId ?: contact?.id)
    }

    fun openGenericShareChooser(
        context: Context,
        message: String,
        contactId: Int? = null
    ): Boolean {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "SafeHer+ Emergency Alert")
            putExtra(Intent.EXTRA_TEXT, message)
        }
        val chooser = Intent.createChooser(shareIntent, "Send Emergency Alert to Contacts").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching { context.startActivity(chooser); true }.getOrDefault(false)
        if (launched) {
            val note = "External messaging chooser opened (delivery unverified)"
            if (contactId != null) {
                GuardianState.updateContactDeliveryStatus(
                    contactId,
                    ContactDeliveryChannelStatus.SHARESHEET_OPENED_UNVERIFIED,
                    note
                )
            } else {
                GuardianState.updateAllPendingContactsDeliveryStatus(
                    ContactDeliveryChannelStatus.SHARESHEET_OPENED_UNVERIFIED,
                    note
                )
            }
        }
        return launched
    }
}
