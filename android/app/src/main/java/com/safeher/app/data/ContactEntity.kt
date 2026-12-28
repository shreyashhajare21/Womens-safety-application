package com.safeher.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.util.UUID

/**
 * Local offline-first Emergency Contact entity stored in existing Room `contacts` table.
 * Ordered by priority ascending (1 = Primary). Supports multi-selection and offline sync.
 */
@Entity(tableName = "contacts")
data class ContactEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val remoteId: Int? = null,
    val clientId: String = UUID.randomUUID().toString(),
    val name: String,
    val countryCode: String = "+91",
    val phone: String,
    val normalizedPhone: String = "",
    val relationship: String = "Family",
    val priority: Int = 1,
    val isSelected: Boolean = true,
    val isSynced: Boolean = false,
    val pendingDelete: Boolean = false,
    val updatedAtEpochMs: Long = System.currentTimeMillis()
) {
    /** Returns dialable E.164 phone number combining country code and subscriber digits. */
    fun dialableNumber(): String {
        if (normalizedPhone.isNotBlank()) return normalizedPhone
        val cleanPhone = phone.replace(Regex("[\\s\\-().]"), "")
        return if (cleanPhone.startsWith("+")) cleanPhone else "$countryCode$cleanPhone"
    }
}
