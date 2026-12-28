package com.safeher.app.data

import android.content.Context
import android.util.Log
import com.safeher.app.network.ContactRequest
import com.safeher.app.network.ContactResponse
import com.safeher.app.network.ContactSelectionRequest
import com.safeher.app.network.ContactTestRequest
import com.safeher.app.network.ContactTestResponse
import com.safeher.app.network.EmergencyContactSettingsRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import com.safeher.app.network.TestedContactItem
import kotlinx.coroutines.flow.Flow

data class ValidatedContactFields(
    val name: String,
    val countryCode: String,
    val localPhone: String,
    val normalizedE164: String,
    val relationship: String,
    val priority: Int
)

/**
 * Pure validation & duplicate-detection helpers for Emergency Contacts.
 * Tested in JVM unit tests alongside Room/API integration.
 */
object ContactValidator {

    val SUPPORTED_COUNTRY_CODES = listOf("+91", "+1", "+44", "+61", "+971", "+65", "+81", "+49")
    val SUPPORTED_RELATIONSHIPS = listOf("Family", "Parent", "Partner", "Friend", "Colleague", "Guardian", "Neighbor", "Other")
    const val PRIVACY_NOTICE =
        "SafeHer+ Emergency Contacts Privacy Notice (v1.0):\n" +
            "• Your trusted contacts stay scoped to your account and are cached locally on this device so SOS works offline.\n" +
            "• Contacts are NEVER messaged or called automatically unless a confirmed SOS alert or active sharing setting is triggered.\n" +
            "• Location links are included only when Location Sharing is enabled.\n" +
            "• Dry-Run Test verifies readiness without sending any real SMS, call, or emergency alert."

    fun validate(
        name: String,
        countryCode: String,
        phone: String,
        relationship: String,
        priority: Int
    ): Result<ValidatedContactFields> {
        val cleanName = name.trim()
        if (cleanName.isEmpty() || cleanName.length > 80) {
            return Result.failure(IllegalArgumentException("Name must be between 1 and 80 characters"))
        }

        val cleanCc = countryCode.replace(Regex("[\\s\\-()]"), "").trim()
        val rawPhone = phone.replace(Regex("[\\s\\-().]"), "").trim()

        if (rawPhone.isEmpty()) {
            return Result.failure(IllegalArgumentException("Phone number is required"))
        }
        if (!Regex("^\\+\\d{1,4}$").matches(cleanCc)) {
            return Result.failure(IllegalArgumentException("Country code must start with '+' and 1–4 digits (e.g. +91, +1)"))
        }

        val localDigits = if (rawPhone.startsWith("+")) {
            if (!rawPhone.startsWith(cleanCc)) {
                return Result.failure(IllegalArgumentException("Phone prefix does not match country code $cleanCc"))
            }
            rawPhone.removePrefix(cleanCc)
        } else {
            rawPhone
        }

        if (!Regex("^\\d{7,12}$").matches(localDigits)) {
            return Result.failure(IllegalArgumentException("Phone number must contain 7 to 12 digits"))
        }
        if (localDigits.all { it == '0' }) {
            return Result.failure(IllegalArgumentException("Invalid phone number"))
        }

        val e164 = "$cleanCc$localDigits"
        if (e164.length !in 9..16) {
            return Result.failure(IllegalArgumentException("Combined international phone number must be 8–15 digits"))
        }

        val cleanRel = relationship.trim().ifEmpty { "Family" }.take(40)
        if (priority !in 1..10) {
            return Result.failure(IllegalArgumentException("Priority must be between 1 and 10"))
        }

        return Result.success(
            ValidatedContactFields(
                name = cleanName,
                countryCode = cleanCc,
                localPhone = localDigits,
                normalizedE164 = e164,
                relationship = cleanRel,
                priority = priority
            )
        )
    }

    fun isDuplicate(
        existingContacts: List<ContactEntity>,
        normalizedE164: String,
        excludingLocalId: Int? = null
    ): Boolean {
        return existingContacts.any { c ->
            !c.pendingDelete &&
                (excludingLocalId == null || c.id != excludingLocalId) &&
                c.dialableNumber() == normalizedE164
        }
    }

    fun buildDryRunReport(
        contacts: List<ContactEntity>,
        settings: LocalContactSettings,
        lat: Double?,
        lng: Double?,
        senderName: String = "SafeHer User"
    ): ContactTestResponse {
        val active = contacts.filter { !it.pendingDelete }.sortedWith(compareBy({ it.priority }, { it.id }))
        val selected = active.filter { it.isSelected }
        val warnings = mutableListOf<String>()
        if (active.isEmpty()) {
            warnings += "No emergency contacts saved yet."
        } else if (selected.isEmpty()) {
            warnings += "Contacts exist, but none are selected for SOS alerts."
        }
        if (!settings.consentAccepted) {
            warnings += "Privacy & emergency-dispatch consent has not been accepted yet."
        }

        val sLat = lat ?: 18.5204
        val sLng = lng ?: 73.8567
        val locText = if (settings.locationSharingEnabled && settings.includeLiveTrackingLink) {
            String.format(java.util.Locale.US, "https://www.openstreetmap.org/?mlat=%.5f&mlon=%.5f", sLat, sLng)
        } else {
            "[Location sharing disabled by user preference]"
        }
        val preview = "[DRY RUN TEST - NO REAL ALERT SENT] SafeHer+ safety check from $senderName: $locText"

        val items = selected.mapIndexed { idx, c ->
            TestedContactItem(
                id = c.remoteId ?: c.id,
                name = c.name,
                phone_normalized = c.dialableNumber(),
                relationship = c.relationship,
                priority = c.priority,
                would_receive_sms = true,
                would_receive_call = settings.emergencyCallingEnabled && (!settings.callPriorityOnly || idx == 0)
            )
        }

        return ContactTestResponse(
            is_dry_run = true,
            real_alert_sent = false,
            status = if (selected.isNotEmpty()) "DRY_RUN_READY" else "NO_CONTACTS_SELECTED",
            total_contacts = active.size,
            selected_count = selected.size,
            primary_contact = items.firstOrNull(),
            tested_contacts = items,
            emergency_calling_enabled = settings.emergencyCallingEnabled,
            location_sharing_enabled = settings.locationSharingEnabled,
            location_sharing_mode = settings.locationSharingMode,
            consent_accepted = settings.consentAccepted,
            simulated_message_preview = preview,
            warnings = warnings
        )
    }
}

/**
 * Offline-first repository coordinating Room `ContactDao`, DataStore `ContactSettingsStore`,
 * and Retrofit `/contacts*` endpoints without duplicating contact tables.
 */
class EmergencyContactsRepository(private val context: Context) {

    private val dao = AppDatabase.getInstance(context).contactDao()

    fun observeContacts(): Flow<List<ContactEntity>> = dao.observeAll()

    fun observeSettings(): Flow<LocalContactSettings> = ContactSettingsStore.observe(context)

    suspend fun refreshFromServer() {
        val bearer = Session.bearer
        if (Session.token.isNullOrBlank()) return
        runCatching {
            val remote = RetrofitClient.api.getContacts(bearer)
            reconcileRemoteContacts(remote)
        }.onFailure {
            Log.w(TAG, "Offline or backend unavailable while refreshing contacts: ${it.message}")
        }
        runCatching {
            val remoteSettings = RetrofitClient.api.getContactSettings(bearer)
            ContactSettingsStore.save(
                context,
                LocalContactSettings(
                    emergencyCallingEnabled = remoteSettings.emergency_calling_enabled,
                    callPriorityOnly = remoteSettings.call_priority_only,
                    callConfirmationRequired = remoteSettings.call_confirmation_required,
                    locationSharingEnabled = remoteSettings.location_sharing_enabled,
                    locationSharingMode = remoteSettings.location_sharing_mode,
                    includeLiveTrackingLink = remoteSettings.include_live_tracking_link,
                    consentAccepted = remoteSettings.consent_accepted,
                    consentTimestamp = remoteSettings.consent_timestamp,
                    privacyPolicyVersion = remoteSettings.privacy_policy_version
                )
            )
        }
    }

    suspend fun addContact(
        name: String,
        countryCode: String,
        phone: String,
        relationship: String,
        priority: Int,
        isSelected: Boolean = true
    ): Result<ContactEntity> {
        val parsed = ContactValidator.validate(name, countryCode, phone, relationship, priority)
            .getOrElse { return Result.failure(it) }

        val existing = dao.getAllActive()
        if (ContactValidator.isDuplicate(existing, parsed.normalizedE164)) {
            return Result.failure(IllegalStateException("Contact ${parsed.normalizedE164} already exists"))
        }

        val remote = if (!Session.token.isNullOrBlank() && GuardianState.isOnline.value) {
            runCatching {
                RetrofitClient.api.addContact(
                    Session.bearer,
                    ContactRequest(
                        name = parsed.name,
                        phone = parsed.localPhone,
                        country_code = parsed.countryCode,
                        relationship = parsed.relationship,
                        priority = parsed.priority,
                        is_selected = isSelected
                    )
                )
            }.getOrNull()
        } else null

        val entity = ContactEntity(
            remoteId = remote?.id,
            name = parsed.name,
            countryCode = parsed.countryCode,
            phone = parsed.localPhone,
            normalizedPhone = parsed.normalizedE164,
            relationship = parsed.relationship,
            priority = parsed.priority,
            isSelected = isSelected,
            isSynced = remote != null,
            pendingDelete = false,
            updatedAtEpochMs = System.currentTimeMillis()
        )
        val rowId = dao.insert(entity)
        return Result.success(entity.copy(id = rowId.toInt()))
    }

    suspend fun updateContact(
        existing: ContactEntity,
        name: String,
        countryCode: String,
        phone: String,
        relationship: String,
        priority: Int,
        isSelected: Boolean
    ): Result<ContactEntity> {
        val parsed = ContactValidator.validate(name, countryCode, phone, relationship, priority)
            .getOrElse { return Result.failure(it) }

        val all = dao.getAllActive()
        if (ContactValidator.isDuplicate(all, parsed.normalizedE164, excludingLocalId = existing.id)) {
            return Result.failure(IllegalStateException("Contact ${parsed.normalizedE164} already exists"))
        }

        val remote = if (existing.remoteId != null && !Session.token.isNullOrBlank() && GuardianState.isOnline.value) {
            runCatching {
                RetrofitClient.api.updateContact(
                    Session.bearer,
                    existing.remoteId,
                    ContactRequest(
                        name = parsed.name,
                        phone = parsed.localPhone,
                        country_code = parsed.countryCode,
                        relationship = parsed.relationship,
                        priority = parsed.priority,
                        is_selected = isSelected
                    )
                )
            }.getOrNull()
        } else null

        val updated = existing.copy(
            name = parsed.name,
            countryCode = parsed.countryCode,
            phone = parsed.localPhone,
            normalizedPhone = parsed.normalizedE164,
            relationship = parsed.relationship,
            priority = parsed.priority,
            isSelected = isSelected,
            isSynced = (existing.remoteId != null && remote != null),
            updatedAtEpochMs = System.currentTimeMillis()
        )
        dao.update(updated)
        return Result.success(updated)
    }

    suspend fun toggleSelection(contact: ContactEntity, selected: Boolean) {
        dao.updateSelection(contact.id, selected)
        syncSelectionToServerIfPossible()
    }

    suspend fun selectAll(selected: Boolean) {
        dao.updateAllSelection(selected)
        syncSelectionToServerIfPossible()
    }

    private suspend fun syncSelectionToServerIfPossible() {
        if (Session.token.isNullOrBlank() || !GuardianState.isOnline.value) return
        val selectedRemoteIds = dao.getSelectedActive().mapNotNull { it.remoteId }
        runCatching {
            RetrofitClient.api.updateContactSelection(Session.bearer, ContactSelectionRequest(selectedRemoteIds))
        }.onSuccess {
            val all = dao.getAllActive()
            all.filter { it.remoteId != null && !it.isSynced }.forEach {
                dao.update(it.copy(isSynced = true))
            }
        }
    }

    suspend fun deleteContact(contact: ContactEntity) {
        if (contact.remoteId == null) {
            dao.delete(contact)
            return
        }
        val deletedRemotely = if (!Session.token.isNullOrBlank() && GuardianState.isOnline.value) {
            runCatching { RetrofitClient.api.deleteContact(Session.bearer, contact.remoteId) }.isSuccess
        } else false

        if (deletedRemotely) {
            dao.delete(contact)
        } else {
            dao.update(contact.copy(pendingDelete = true, isSynced = false, updatedAtEpochMs = System.currentTimeMillis()))
        }
    }

    suspend fun saveSettings(updated: LocalContactSettings): LocalContactSettings {
        ContactSettingsStore.save(context, updated)
        if (!Session.token.isNullOrBlank() && GuardianState.isOnline.value) {
            runCatching {
                val res = RetrofitClient.api.updateContactSettings(
                    Session.bearer,
                    EmergencyContactSettingsRequest(
                        emergency_calling_enabled = updated.emergencyCallingEnabled,
                        call_priority_only = updated.callPriorityOnly,
                        call_confirmation_required = updated.callConfirmationRequired,
                        location_sharing_enabled = updated.locationSharingEnabled,
                        location_sharing_mode = updated.locationSharingMode,
                        include_live_tracking_link = updated.includeLiveTrackingLink,
                        consent_accepted = updated.consentAccepted
                    )
                )
                val synced = updated.copy(consentTimestamp = res.consent_timestamp)
                ContactSettingsStore.save(context, synced)
                return synced
            }
        }
        return updated
    }

    suspend fun runDryRunTest(lat: Double?, lng: Double?): ContactTestResponse {
        val localContacts = dao.getAllActive()
        val settings = ContactSettingsStore.load(context)
        if (!Session.token.isNullOrBlank() && GuardianState.isOnline.value) {
            // Ensure local pending contacts are synced before running server dry-run, or fall back locally
            val serverResult = runCatching {
                RetrofitClient.api.testEmergencyContacts(
                    Session.bearer,
                    ContactTestRequest(lat = lat, lng = lng, include_sample_location = true)
                )
            }.getOrNull()
            if (serverResult != null) return serverResult
        }
        return ContactValidator.buildDryRunReport(localContacts, settings, lat, lng)
    }

    /** Called by SafeHerSyncWorker when online. */
    suspend fun syncPendingWithServer() {
        if (Session.token.isNullOrBlank()) return
        val bearer = Session.bearer

        // 1. Flush pending deletes
        for (c in dao.getPendingDeletes()) {
            val rid = c.remoteId
            if (rid == null || runCatching { RetrofitClient.api.deleteContact(bearer, rid) }.isSuccess) {
                dao.delete(c)
            }
        }

        // 2. Flush unsynced inserts/updates
        for (c in dao.getUnsynced()) {
            if (c.remoteId == null) {
                runCatching {
                    RetrofitClient.api.addContact(
                        bearer,
                        ContactRequest(
                            name = c.name,
                            phone = c.phone,
                            country_code = c.countryCode,
                            relationship = c.relationship,
                            priority = c.priority,
                            is_selected = c.isSelected
                        )
                    )
                }.onSuccess { resp ->
                    dao.update(c.copy(remoteId = resp.id, isSynced = true))
                }
            } else {
                runCatching {
                    RetrofitClient.api.updateContact(
                        bearer,
                        c.remoteId,
                        ContactRequest(
                            name = c.name,
                            phone = c.phone,
                            country_code = c.countryCode,
                            relationship = c.relationship,
                            priority = c.priority,
                            is_selected = c.isSelected
                        )
                    )
                }.onSuccess {
                    dao.update(c.copy(isSynced = true))
                }
            }
        }

        // 3. Reconcile authoritative remote list for offline caching
        runCatching {
            val remote = RetrofitClient.api.getContacts(bearer)
            reconcileRemoteContacts(remote)
        }
    }

    private suspend fun reconcileRemoteContacts(remoteList: List<ContactResponse>) {
        val unsyncedNorms = dao.getUnsynced().map { it.dialableNumber() }.toSet()
        val pendingDeleteRemoteIds = dao.getPendingDeletes().mapNotNull { it.remoteId }.toSet()

        for (r in remoteList) {
            if (r.id in pendingDeleteRemoteIds) continue
            val e164 = r.phone_normalized ?: "${r.country_code}${r.phone}"
            if (e164 in unsyncedNorms) continue

            val existing = dao.findByRemoteId(r.id) ?: dao.findByNormalizedPhone(e164)
            if (existing == null) {
                dao.insert(
                    ContactEntity(
                        remoteId = r.id,
                        name = r.name,
                        countryCode = r.country_code,
                        phone = r.phone,
                        normalizedPhone = e164,
                        relationship = r.relationship,
                        priority = r.priority,
                        isSelected = r.is_selected,
                        isSynced = true,
                        pendingDelete = false
                    )
                )
            } else if (existing.isSynced) {
                dao.update(
                    existing.copy(
                        remoteId = r.id,
                        name = r.name,
                        countryCode = r.country_code,
                        phone = r.phone,
                        normalizedPhone = e164,
                        relationship = r.relationship,
                        priority = r.priority,
                        isSelected = r.is_selected,
                        isSynced = true
                    )
                )
            }
        }
    }

    companion object {
        private const val TAG = "EmergencyContactsRepo"
    }
}
