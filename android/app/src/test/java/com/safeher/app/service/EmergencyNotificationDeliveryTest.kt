package com.safeher.app.service

import com.safeher.app.data.ContactDeliveryChannelStatus
import com.safeher.app.data.ContactEntity
import com.safeher.app.data.NetworkDeliveryState
import org.junit.Assert.*
import org.junit.Test

class EmergencyNotificationDeliveryTest {

    @Test
    fun emergencyMessageIncludesNameStatusTimestampGoogleMapsAndTrackingLink() {
        val ts = 1_766_750_000_000L
        val msg = EmergencyNotificationFormatter.buildEmergencyMessage(
            displayName = "Ananya Verma",
            emergencyStatus = "MANUAL_SOS_BUTTON",
            timestampEpochMs = ts,
            lat = 18.520412,
            lng = 73.856743,
            trackingUrl = "https://safeher.example/track/tok123",
            shareLocationEnabled = true,
            includeLiveTrackingLink = true
        )

        assertTrue(msg.contains("EMERGENCY SOS - Ananya Verma"))
        assertTrue(msg.contains("Status: MANUAL_SOS_BUTTON"))
        assertTrue(msg.contains("Time: "))
        assertTrue(msg.contains("https://www.google.com/maps/search/?api=1&query=18.520412,73.856743"))
        assertTrue(msg.contains("Live Tracking Link: https://safeher.example/track/tok123"))
    }

    @Test
    fun emergencyMessageHandlesMissingGpsAndPrivacySetting() {
        val msgNoGps = EmergencyNotificationFormatter.buildEmergencyMessage(
            displayName = null,
            emergencyStatus = "VOICE_DISTRESS",
            timestampEpochMs = 1_766_750_000_000L,
            lat = null,
            lng = null,
            trackingUrl = null
        )
        assertTrue(msgNoGps.contains("SafeHer+ User"))
        assertTrue(msgNoGps.contains("GPS coordinates currently unavailable"))
        assertFalse(msgNoGps.contains("Live Tracking Link"))

        val msgPrivacyOff = EmergencyNotificationFormatter.buildEmergencyMessage(
            displayName = "Riya",
            emergencyStatus = "MANUAL_SOS",
            timestampEpochMs = 1_766_750_000_000L,
            lat = 18.52,
            lng = 73.85,
            trackingUrl = "https://safeher.example/track/secret",
            shareLocationEnabled = false
        )
        assertTrue(msgPrivacyOff.contains("Sharing disabled in user settings"))
        assertFalse(msgPrivacyOff.contains("maps/search"))
        assertFalse(msgPrivacyOff.contains("track/secret"))
    }

    @Test
    fun smsComposerAndWhatsAppUrisTargetContactsWithoutSendSmsPermission() {
        val smsUri = EmergencyNotificationFormatter.buildSmsComposerUriString(
            listOf("+919876543210", "+919876543211")
        )
        assertEquals("smsto:+919876543210;+919876543211", smsUri)

        val waUri = EmergencyNotificationFormatter.buildWhatsAppUriString(
            "+91 98765-43210",
            "EMERGENCY SOS!"
        )
        assertTrue(waUri.startsWith("https://wa.me/919876543210?text="))
        assertTrue(waUri.contains("EMERGENCY+SOS"))
    }

    @Test
    fun honestDeliveryClassificationNeverClaimsMockOrComposerAsConfirmed() {
        val contacts = listOf(
            ContactEntity(
                id = 1,
                name = "Mom",
                countryCode = "+91",
                phone = "9876543210",
                normalizedPhone = "+919876543210",
                relationship = "Parent",
                priority = 1,
                isSelected = true
            )
        )
        val initialRecords = EmergencyNotificationFormatter.toInitialDeliveryRecords(contacts)
        assertEquals(1, initialRecords.size)
        assertEquals(ContactDeliveryChannelStatus.READY_FOR_USER_ACTION, initialRecords[0].channelStatus)

        val (simState, simMsg) = EmergencyNotificationFormatter.classifyBackendNetworkResult(
            status = "simulated_mock_unverified",
            verified = false,
            dispatchAttempts = 1
        )
        assertEquals(NetworkDeliveryState.RECORDED_SIMULATED_UNVERIFIED, simState)
        assertTrue(simMsg.contains("unverified", ignoreCase = true))

        val (fcmState, _) = EmergencyNotificationFormatter.classifyBackendNetworkResult(
            status = "fcm_accepted",
            verified = true,
            dispatchAttempts = 1
        )
        assertEquals(NetworkDeliveryState.SENT_FCM_ACCEPTED, fcmState)

        val (failState, _) = EmergencyNotificationFormatter.classifyBackendNetworkResult(
            status = "failed",
            verified = false,
            dispatchAttempts = 2
        )
        assertEquals(NetworkDeliveryState.FAILED_RETRY_NEEDED, failState)
    }
}
