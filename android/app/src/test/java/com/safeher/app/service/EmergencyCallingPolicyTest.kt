package com.safeher.app.service

import com.safeher.app.data.ContactEntity
import com.safeher.app.data.EmergencyCallCandidate
import com.safeher.app.data.EmergencyCallContactStatus
import com.safeher.app.data.EmergencyCallingSessionSnapshot
import com.safeher.app.data.GuardianState
import com.safeher.app.data.LocationFreshnessLevel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class EmergencyCallingPolicyTest {

    @After
    fun tearDown() {
        GuardianState.setEmergencyCalling(null)
    }

    @Test
    fun contactsAreOrderedByPriorityAndFallbackToAllWhenUnselected() {
        val mixed = listOf(
            ContactEntity(id = 10, name = "Friend", phone = "9876543212", priority = 3, isSelected = true),
            ContactEntity(id = 11, name = "Mom", phone = "9876543210", priority = 1, isSelected = true),
            ContactEntity(id = 12, name = "Unchecked", phone = "9876543299", priority = 1, isSelected = false)
        )
        val orderedSelected = EmergencyCallPolicy.orderContactsByPriority(mixed)
        assertEquals(listOf("Mom", "Friend"), orderedSelected.map { it.name })

        val noneSelected = mixed.map { it.copy(isSelected = false) }
        val fallbackOrdered = EmergencyCallPolicy.orderContactsByPriority(noneSelected)
        assertEquals(listOf("Mom", "Unchecked", "Friend"), fallbackOrdered.map { it.name })
    }

    @Test
    fun safeTestModeBlocksPublicEmergencyNumbersAndPermitsNonEmergencyContacts() {
        for (shortcode in listOf("911", "112", "100", "108", "999")) {
            assertTrue(EmergencyCallPolicy.isPublicEmergencyNumber(shortcode))
            val res = EmergencyCallPolicy.evaluateDialReadiness(
                hasTelephonyHardware = true,
                hasSimCard = true,
                isAirplaneMode = false,
                rawPhoneNumber = shortcode,
                isSafeTestMode = true
            )
            assertFalse(res.canOpenDialer)
            assertEquals(EmergencyCallContactStatus.BLOCKED_EMERGENCY_SHORTCODE, res.blockingStatus)
        }

        val ok = EmergencyCallPolicy.evaluateDialReadiness(
            hasTelephonyHardware = true,
            hasSimCard = true,
            isAirplaneMode = false,
            rawPhoneNumber = "+91 98765-43210",
            isSafeTestMode = true
        )
        assertTrue(ok.canOpenDialer)
        assertEquals("tel:+919876543210", ok.dialUriString)
    }

    @Test
    fun handlesSimAbsentAirplaneModeNoHardwareAndInvalidNumbers() {
        val noSim = EmergencyCallPolicy.evaluateDialReadiness(
            hasTelephonyHardware = true,
            hasSimCard = false,
            isAirplaneMode = false,
            rawPhoneNumber = "+919876543210",
            isSafeTestMode = false
        )
        assertFalse(noSim.canOpenDialer)
        assertEquals(EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE, noSim.blockingStatus)
        assertTrue(noSim.reason.contains("SIM", ignoreCase = true))

        val airplane = EmergencyCallPolicy.evaluateDialReadiness(
            hasTelephonyHardware = true,
            hasSimCard = true,
            isAirplaneMode = true,
            rawPhoneNumber = "+919876543210",
            isSafeTestMode = false
        )
        assertFalse(airplane.canOpenDialer)
        assertEquals(EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE, airplane.blockingStatus)
        assertTrue(airplane.reason.contains("Airplane", ignoreCase = true))

        val noHw = EmergencyCallPolicy.evaluateDialReadiness(
            hasTelephonyHardware = false,
            hasSimCard = true,
            isAirplaneMode = false,
            rawPhoneNumber = "+919876543210",
            isSafeTestMode = false
        )
        assertFalse(noHw.canOpenDialer)
        assertEquals(EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE, noHw.blockingStatus)

        for (bad in listOf("", "123", "0000000000")) {
            val inv = EmergencyCallPolicy.evaluateDialReadiness(
                hasTelephonyHardware = true,
                hasSimCard = true,
                isAirplaneMode = false,
                rawPhoneNumber = bad,
                isSafeTestMode = false
            )
            assertFalse(inv.canOpenDialer)
            assertEquals(EmergencyCallContactStatus.BLOCKED_INVALID_NUMBER, inv.blockingStatus)
        }
    }

    @Test
    fun sequentialContactProgressionAndProtectedCancellationLifecycle() {
        val c1 = EmergencyCallCandidate(
            contactId = 1, name = "Mom", rawPhone = "9876543210", normalizedPhone = "+919876543210",
            relationship = "Parent", priority = 1, isSelected = true
        )
        val c2 = EmergencyCallCandidate(
            contactId = 2, name = "Sister", rawPhone = "9876543211", normalizedPhone = "+919876543211",
            relationship = "Family", priority = 2, isSelected = true
        )
        GuardianState.setEmergencyCalling(
            EmergencyCallingSessionSnapshot(
                emergencyStatus = "ACTIVE_SOS",
                triggerReason = "manual_sos_button",
                candidates = listOf(c1, c2)
            )
        )

        assertEquals(1, GuardianState.emergencyCalling.value!!.currentCandidate!!.contactId)
        assertTrue(GuardianState.emergencyCalling.value!!.hasNextCandidate)

        // Proceed from P1 -> P2
        EmergencyCallController.proceedToNextContact()
        val afterNext = GuardianState.emergencyCalling.value!!
        assertEquals(1, afterNext.activeIndex)
        assertEquals(2, afterNext.currentCandidate!!.contactId)
        assertEquals(EmergencyCallContactStatus.SKIPPED_OR_NO_ANSWER, afterNext.candidates[0].status)
        assertFalse(afterNext.hasNextCandidate)

        // Cancel workflow
        EmergencyCallController.cancelCallingWorkflow()
        val cancelled = GuardianState.emergencyCalling.value!!
        assertTrue(cancelled.isCancelled)
        assertEquals("CALLING_CANCELLED", cancelled.emergencyStatus)
        assertEquals(EmergencyCallContactStatus.CALL_CANCELLED_BY_USER, cancelled.candidates[1].status)

        // Restart queue returns cleanly to P1
        GuardianState.restartCallingQueue()
        val restarted = GuardianState.emergencyCalling.value!!
        assertFalse(restarted.isCancelled)
        assertEquals(0, restarted.activeIndex)
    }

    @Test
    fun silentBackgroundActionCallIsBlockedAndLocationFreshnessClassifiesAges() {
        assertFalse(EmergencyCallPolicy.shouldAllowSilentBackgroundActionCall(isSosActive = true, emergencyCallingOptIn = true))

        val now = 2_000_000_000L
        assertEquals(LocationFreshnessLevel.UNAVAILABLE, EmergencyCallPolicy.classifyLocationFreshness(0L, now).level)
        assertEquals(LocationFreshnessLevel.FRESH, EmergencyCallPolicy.classifyLocationFreshness(now - 5_000L, now).level)
        assertEquals(LocationFreshnessLevel.AGING, EmergencyCallPolicy.classifyLocationFreshness(now - 90_000L, now).level)
        assertEquals(LocationFreshnessLevel.STALE, EmergencyCallPolicy.classifyLocationFreshness(now - 600_000L, now).level)
    }
}
