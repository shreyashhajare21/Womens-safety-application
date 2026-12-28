package com.safeher.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyContactsValidationTest {

    @Test
    fun testValidContactFormatsAndSanitizesPhone() {
        val res = ContactValidator.validate(
            name = "  Mom  ",
            countryCode = "+91",
            phone = "98765-43210",
            relationship = "Parent",
            priority = 1
        )
        assertTrue(res.isSuccess)
        val parsed = res.getOrThrow()
        assertEquals("Mom", parsed.name)
        assertEquals("+91", parsed.countryCode)
        assertEquals("9876543210", parsed.localPhone)
        assertEquals("+919876543210", parsed.normalizedE164)
        assertEquals(1, parsed.priority)
    }

    @Test
    fun testInvalidPhoneCountryCodeAndPriorityRejected() {
        assertTrue(ContactValidator.validate("", "+91", "9876543210", "Family", 1).isFailure)
        assertTrue(ContactValidator.validate("Mom", "91", "9876543210", "Family", 1).isFailure)
        assertTrue(ContactValidator.validate("Mom", "+91", "12345", "Family", 1).isFailure)
        assertTrue(ContactValidator.validate("Mom", "+91", "0000000000", "Family", 1).isFailure)
        assertTrue(ContactValidator.validate("Mom", "+91", "9876543210", "Family", 0).isFailure)
    }

    @Test
    fun testDuplicateDetectionRespectsSelfEditAndPendingDeletes() {
        val existing = listOf(
            ContactEntity(
                id = 1,
                name = "Mom",
                countryCode = "+91",
                phone = "9876543210",
                normalizedPhone = "+919876543210",
                priority = 1
            ),
            ContactEntity(
                id = 2,
                name = "Old Contact",
                countryCode = "+91",
                phone = "9999988888",
                normalizedPhone = "+919999988888",
                pendingDelete = true
            )
        )

        assertTrue(ContactValidator.isDuplicate(existing, "+919876543210"))
        assertFalse(ContactValidator.isDuplicate(existing, "+919876543210", excludingLocalId = 1))
        assertFalse(ContactValidator.isDuplicate(existing, "+919999988888"))
        assertFalse(ContactValidator.isDuplicate(existing, "+919111122222"))
    }

    @Test
    fun testDryRunReportOrdersByPriorityAndHonorsPreferences() {
        val contacts = listOf(
            ContactEntity(id = 1, name = "Friend", countryCode = "+91", phone = "9000000002", normalizedPhone = "+919000000002", relationship = "Friend", priority = 2, isSelected = true),
            ContactEntity(id = 2, name = "Mom", countryCode = "+91", phone = "9000000001", normalizedPhone = "+919000000001", relationship = "Parent", priority = 1, isSelected = true),
            ContactEntity(id = 3, name = "Unselected", countryCode = "+91", phone = "9000000003", normalizedPhone = "+919000000003", relationship = "Other", priority = 3, isSelected = false)
        )
        val settings = LocalContactSettings(
            emergencyCallingEnabled = true,
            callPriorityOnly = true,
            locationSharingEnabled = false,
            consentAccepted = true
        )

        val report = ContactValidator.buildDryRunReport(contacts, settings, 18.5204, 73.8567, "Shreya")
        assertTrue(report.is_dry_run)
        assertFalse(report.real_alert_sent)
        assertEquals("DRY_RUN_READY", report.status)
        assertEquals(3, report.total_contacts)
        assertEquals(2, report.selected_count)
        assertEquals("Mom", report.primary_contact?.name)
        assertTrue(report.tested_contacts[0].would_receive_call)
        assertFalse(report.tested_contacts[1].would_receive_call)
        assertTrue(report.simulated_message_preview.contains("Location sharing disabled"))
    }
}
