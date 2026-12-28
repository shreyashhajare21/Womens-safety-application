package com.safeher.app.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.ContactEntity
import com.safeher.app.data.ContactSettingsStore
import com.safeher.app.data.EmergencyCallCandidate
import com.safeher.app.data.EmergencyCallContactStatus
import com.safeher.app.data.EmergencyCallingSessionSnapshot
import com.safeher.app.data.GuardianState
import com.safeher.app.data.LocationFreshnessLevel

data class NumberValidationResult(
    val isValid: Boolean,
    val normalizedNumber: String,
    val isPublicEmergencyShortCode: Boolean,
    val errorReason: String? = null
)

data class LocationFreshnessSummary(
    val level: LocationFreshnessLevel,
    val ageSeconds: Long,
    val displayText: String
)

data class TelephonyEnvironment(
    val hasTelephonyHardware: Boolean,
    val hasSimCard: Boolean,
    val isAirplaneMode: Boolean,
    val simStateLabel: String,
    val warningMessage: String?
)

data class DialReadinessDecision(
    val canOpenDialer: Boolean,
    val blockingStatus: EmergencyCallContactStatus? = null,
    val reason: String,
    val dialUriString: String? = null
)

/**
 * Pure JVM-testable policy for emergency calling, telephony edge cases, safe test mode,
 * location freshness calculation, and permission/Play-policy safeguards.
 */
object EmergencyCallPolicy {

    /** Well-known public emergency short-codes that MUST NEVER be dialed automatically in tests. */
    val PUBLIC_EMERGENCY_SHORTCODES = setOf(
        "112", "911", "999", "000", "110", "119",
        "100", "101", "102", "108", "181", "1091"
    )

    fun normalizeDialNumber(raw: String?): String {
        val trimmed = (raw ?: "").trim()
        if (trimmed.isEmpty()) return ""
        val hasPlus = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        if (digits.isEmpty()) return ""
        return if (hasPlus) "+$digits" else digits
    }

    fun isPublicEmergencyNumber(raw: String?): Boolean {
        val norm = normalizeDialNumber(raw).removePrefix("+")
        return norm in PUBLIC_EMERGENCY_SHORTCODES
    }

    fun validateDialableNumber(raw: String?): NumberValidationResult {
        val norm = normalizeDialNumber(raw)
        if (norm.isEmpty()) {
            return NumberValidationResult(
                isValid = false,
                normalizedNumber = "",
                isPublicEmergencyShortCode = false,
                errorReason = "Phone number is empty"
            )
        }
        val digitsOnly = norm.removePrefix("+")
        if (digitsOnly in PUBLIC_EMERGENCY_SHORTCODES) {
            return NumberValidationResult(
                isValid = false,
                normalizedNumber = norm,
                isPublicEmergencyShortCode = true,
                errorReason = "Public emergency short-code ($norm) cannot be used in automated or test workflows"
            )
        }
        if (digitsOnly.length < 7 || digitsOnly.length > 15) {
            return NumberValidationResult(
                isValid = false,
                normalizedNumber = norm,
                isPublicEmergencyShortCode = false,
                errorReason = "Phone number must have 7–15 digits"
            )
        }
        if (digitsOnly.all { it == '0' }) {
            return NumberValidationResult(
                isValid = false,
                normalizedNumber = norm,
                isPublicEmergencyShortCode = false,
                errorReason = "Invalid placeholder all-zero phone number"
            )
        }
        return NumberValidationResult(
            isValid = true,
            normalizedNumber = norm,
            isPublicEmergencyShortCode = false
        )
    }

    fun buildDialUriString(normalizedNumber: String): String = "tel:$normalizedNumber"

    fun buildDialUri(normalizedNumber: String): Uri = Uri.parse(buildDialUriString(normalizedNumber))

    fun orderContactsByPriority(contacts: List<ContactEntity>): List<ContactEntity> {
        val active = contacts.filter { !it.pendingDelete }
        val selected = active.filter { it.isSelected }
        val pool = if (selected.isNotEmpty()) selected else active
        return pool.sortedWith(compareBy<ContactEntity> { it.priority }.thenBy { it.id })
    }

    fun evaluateDialReadiness(
        hasTelephonyHardware: Boolean,
        hasSimCard: Boolean,
        isAirplaneMode: Boolean,
        rawPhoneNumber: String?,
        isSafeTestMode: Boolean
    ): DialReadinessDecision {
        val numCheck = validateDialableNumber(rawPhoneNumber)
        if (!numCheck.isValid) {
            val status = if (numCheck.isPublicEmergencyShortCode && isSafeTestMode) {
                EmergencyCallContactStatus.BLOCKED_EMERGENCY_SHORTCODE
            } else if (numCheck.isPublicEmergencyShortCode) {
                EmergencyCallContactStatus.READY
            } else {
                EmergencyCallContactStatus.BLOCKED_INVALID_NUMBER
            }
            if (numCheck.isPublicEmergencyShortCode && !isSafeTestMode) {
                // Allow manual dialer pre-fill in real emergency if explicitly stored, never automated
                return DialReadinessDecision(
                    canOpenDialer = hasTelephonyHardware && !isAirplaneMode && hasSimCard,
                    blockingStatus = if (!hasTelephonyHardware || isAirplaneMode || !hasSimCard)
                        EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE else null,
                    reason = if (isAirplaneMode) "Airplane Mode is active — disable to place cellular calls"
                    else if (!hasSimCard) "No active SIM card detected"
                    else if (!hasTelephonyHardware) "Device lacks voice calling hardware"
                    else "Ready to open system dialer (ACTION_DIAL)",
                    dialUriString = buildDialUriString(numCheck.normalizedNumber)
                )
            }
            return DialReadinessDecision(
                canOpenDialer = false,
                blockingStatus = status,
                reason = numCheck.errorReason ?: "Invalid phone number"
            )
        }

        if (!hasTelephonyHardware) {
            return DialReadinessDecision(
                canOpenDialer = false,
                blockingStatus = EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE,
                reason = "This device has no cellular voice telephony capability"
            )
        }
        if (isAirplaneMode) {
            return DialReadinessDecision(
                canOpenDialer = false,
                blockingStatus = EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE,
                reason = "Airplane mode is ON — turn off Airplane mode to place a call (Wi-Fi/offline location sharing remains active)",
                dialUriString = buildDialUriString(numCheck.normalizedNumber)
            )
        }
        if (!hasSimCard) {
            return DialReadinessDecision(
                canOpenDialer = false,
                blockingStatus = EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE,
                reason = "No active SIM card detected — use WhatsApp/Wi-Fi messaging or Share instead"
            )
        }
        return DialReadinessDecision(
            canOpenDialer = true,
            reason = if (isSafeTestMode) {
                "Safe Test Mode ready — opens system dialer pre-filled with ${numCheck.normalizedNumber} without placing any call"
            } else {
                "Ready to open system dialer (ACTION_DIAL) — you must press Call to connect"
            },
            dialUriString = buildDialUriString(numCheck.normalizedNumber)
        )
    }

    /**
     * Policy audit result: direct silent ACTION_CALL is intentionally disabled in SafeHer+
     * due to Android 10+ background launch blocks, dangerous CALL_PHONE permission friction,
     * Telecom emergency-number blocks, and Google Play policy compliance.
     */
    fun shouldAllowSilentBackgroundActionCall(
        @Suppress("UNUSED_PARAMETER") isSosActive: Boolean,
        @Suppress("UNUSED_PARAMETER") emergencyCallingOptIn: Boolean
    ): Boolean = false

    fun classifyLocationFreshness(
        lastFixEpochMs: Long,
        nowEpochMs: Long = System.currentTimeMillis()
    ): LocationFreshnessSummary {
        if (lastFixEpochMs <= 0L) {
            return LocationFreshnessSummary(
                level = LocationFreshnessLevel.UNAVAILABLE,
                ageSeconds = -1L,
                displayText = "GPS Unavailable"
            )
        }
        val ageSec = ((nowEpochMs - lastFixEpochMs) / 1000L).coerceAtLeast(0L)
        return when {
            ageSec < 30L -> LocationFreshnessSummary(
                level = LocationFreshnessLevel.FRESH,
                ageSeconds = ageSec,
                displayText = "Fresh (${ageSec}s ago)"
            )
            ageSec < 180L -> LocationFreshnessSummary(
                level = LocationFreshnessLevel.AGING,
                ageSeconds = ageSec,
                displayText = "Aging (${ageSec}s ago)"
            )
            else -> LocationFreshnessSummary(
                level = LocationFreshnessLevel.STALE,
                ageSeconds = ageSec,
                displayText = "Stale (${ageSec / 60}m ago)"
            )
        }
    }
}

/**
 * Coordinates user-confirmed emergency calling using Android's ACTION_DIAL dialer handoff.
 * Never places silent background calls and never dials public emergency numbers during tests.
 */
object EmergencyCallController {

    fun inspectTelephonyEnvironment(context: Context): TelephonyEnvironment {
        val pm = context.packageManager
        val hasHardware = runCatching {
            pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        }.getOrDefault(true)

        val airplaneOn = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        }.getOrDefault(false)

        val tm = context.getSystemService(TelephonyManager::class.java)
        val phoneTypeNone = tm?.phoneType == TelephonyManager.PHONE_TYPE_NONE
        val simState = runCatching { tm?.simState ?: TelephonyManager.SIM_STATE_UNKNOWN }
            .getOrDefault(TelephonyManager.SIM_STATE_UNKNOWN)

        val simReady = simState == TelephonyManager.SIM_STATE_READY
        val simLabel = when (simState) {
            TelephonyManager.SIM_STATE_READY -> "READY"
            TelephonyManager.SIM_STATE_ABSENT -> "ABSENT"
            TelephonyManager.SIM_STATE_PIN_REQUIRED -> "PIN_LOCKED"
            TelephonyManager.SIM_STATE_PUK_REQUIRED -> "PUK_LOCKED"
            TelephonyManager.SIM_STATE_NOT_READY -> "NOT_READY"
            TelephonyManager.SIM_STATE_PERM_DISABLED -> "DISABLED"
            else -> "UNKNOWN"
        }

        val effectiveHardware = hasHardware && !phoneTypeNone
        val warning = when {
            airplaneOn -> "Airplane mode is ON — cellular voice calls cannot connect"
            !effectiveHardware -> "No cellular voice hardware detected on this device"
            !simReady -> "SIM card not ready ($simLabel) — use Wi-Fi messaging or SMS fallback check"
            else -> null
        }

        return TelephonyEnvironment(
            hasTelephonyHardware = effectiveHardware,
            hasSimCard = simReady,
            isAirplaneMode = airplaneOn,
            simStateLabel = simLabel,
            warningMessage = warning
        )
    }

    suspend fun prepareCallingSession(
        context: Context,
        triggerReason: String,
        emergencyStatus: String,
        isSafeTestMode: Boolean = false
    ): EmergencyCallingSessionSnapshot {
        val appCtx = context.applicationContext
        val env = inspectTelephonyEnvironment(appCtx)
        val settings = ContactSettingsStore.load(appCtx)
        val allContacts = AppDatabase.getInstance(appCtx).contactDao().getAllActive()
        val ordered = EmergencyCallPolicy.orderContactsByPriority(allContacts)

        val candidates = ordered.map { contact ->
            val dialNum = contact.dialableNumber()
            val readiness = EmergencyCallPolicy.evaluateDialReadiness(
                hasTelephonyHardware = env.hasTelephonyHardware,
                hasSimCard = env.hasSimCard,
                isAirplaneMode = env.isAirplaneMode,
                rawPhoneNumber = dialNum,
                isSafeTestMode = isSafeTestMode
            )
            EmergencyCallCandidate(
                contactId = contact.id,
                name = contact.name,
                rawPhone = contact.phone,
                normalizedPhone = EmergencyCallPolicy.normalizeDialNumber(dialNum).ifBlank { dialNum },
                relationship = contact.relationship,
                priority = contact.priority,
                isSelected = contact.isSelected,
                status = readiness.blockingStatus ?: EmergencyCallContactStatus.READY,
                statusDetail = readiness.reason
            )
        }

        val snapshot = EmergencyCallingSessionSnapshot(
            emergencyStatus = emergencyStatus,
            triggerReason = triggerReason,
            isSafeTestMode = isSafeTestMode,
            activeIndex = 0,
            priorityOnly = if (isSafeTestMode) false else settings.callPriorityOnly,
            hasSimCard = env.hasSimCard,
            isAirplaneMode = env.isAirplaneMode,
            hasTelephonyHardware = env.hasTelephonyHardware,
            environmentWarning = env.warningMessage,
            isCancelled = false,
            candidates = candidates
        )
        GuardianState.setEmergencyCalling(snapshot)
        return snapshot
    }

    fun buildDialerIntent(phoneNumber: String): Intent {
        val norm = EmergencyCallPolicy.normalizeDialNumber(phoneNumber)
        return Intent(Intent.ACTION_DIAL, EmergencyCallPolicy.buildDialUri(norm)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun openDialerForCurrentCandidate(context: Context): Pair<Boolean, String> {
        val session = GuardianState.emergencyCalling.value
            ?: return false to "No emergency calling session prepared"
        val current = session.currentCandidate
            ?: return false to "No emergency contact available to call"

        val env = inspectTelephonyEnvironment(context)
        val readiness = EmergencyCallPolicy.evaluateDialReadiness(
            hasTelephonyHardware = env.hasTelephonyHardware,
            hasSimCard = env.hasSimCard,
            isAirplaneMode = env.isAirplaneMode,
            rawPhoneNumber = current.normalizedPhone,
            isSafeTestMode = session.isSafeTestMode
        )

        if (!readiness.canOpenDialer) {
            val status = readiness.blockingStatus ?: EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE
            GuardianState.updateCallingCandidateStatus(current.contactId, status, readiness.reason)
            return false to readiness.reason
        }

        val dialIntent = buildDialerIntent(current.normalizedPhone)
        val launched = runCatching {
            context.startActivity(dialIntent)
            true
        }.getOrDefault(false)

        return if (launched) {
            val detail = if (session.isSafeTestMode) {
                "SAFE TEST: System dialer opened for ${current.name} — verify number & close without placing a call"
            } else {
                "System dialer opened for ${current.name} (ACTION_DIAL) — press Call to connect or proceed to next contact"
            }
            GuardianState.updateCallingCandidateStatus(
                current.contactId,
                EmergencyCallContactStatus.DIALER_OPENED,
                detail
            )
            true to detail
        } else {
            val err = "No Phone / Dialer app found on this device to handle ACTION_DIAL"
            GuardianState.updateCallingCandidateStatus(
                current.contactId,
                EmergencyCallContactStatus.BLOCKED_TELEPHONY_UNAVAILABLE,
                err
            )
            false to err
        }
    }

    fun proceedToNextContact() {
        GuardianState.advanceCallingToNextContact()
    }

    fun cancelCallingWorkflow() {
        GuardianState.markCallingCancelled()
    }
}
