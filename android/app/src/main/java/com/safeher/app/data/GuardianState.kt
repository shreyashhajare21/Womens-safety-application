package com.safeher.app.data

import com.safeher.app.network.RiskFactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class ContactDeliveryChannelStatus {
    READY_FOR_USER_ACTION,
    SMS_COMPOSER_OPENED_UNVERIFIED,
    WHATSAPP_OPENED_UNVERIFIED,
    SHARESHEET_OPENED_UNVERIFIED,
    USER_CONFIRMED_SENT
}

enum class NetworkDeliveryState {
    PENDING,
    SENT_FCM_ACCEPTED,
    RECORDED_SIMULATED_UNVERIFIED,
    QUEUED_OFFLINE_RETRY_PENDING,
    FAILED_RETRY_NEEDED
}

data class ContactDeliveryRecord(
    val contactId: Int,
    val name: String,
    val phoneNumber: String,
    val relationship: String,
    val priority: Int,
    val channelStatus: ContactDeliveryChannelStatus = ContactDeliveryChannelStatus.READY_FOR_USER_ACTION,
    val statusDetail: String = "Requires user confirmation to send via SMS or messaging app",
    val updatedAtEpochMs: Long = System.currentTimeMillis()
)

data class EmergencyDeliverySnapshot(
    val alertClientId: String,
    val remoteAlertId: Int? = null,
    val reason: String,
    val timestampEpochMs: Long,
    val formattedMessage: String,
    val googleMapsUrl: String? = null,
    val trackingUrl: String? = null,
    val networkState: NetworkDeliveryState = NetworkDeliveryState.PENDING,
    val networkDetail: String = "Submitting emergency alert to SafeHer backend...",
    val retryCount: Int = 0,
    val contacts: List<ContactDeliveryRecord> = emptyList()
)

enum class EmergencyCallContactStatus {
    READY,
    DIALER_OPENED,
    SKIPPED_OR_NO_ANSWER,
    CALL_CANCELLED_BY_USER,
    BLOCKED_INVALID_NUMBER,
    BLOCKED_TELEPHONY_UNAVAILABLE,
    BLOCKED_EMERGENCY_SHORTCODE
}

enum class LocationFreshnessLevel {
    FRESH,
    AGING,
    STALE,
    UNAVAILABLE
}

data class EmergencyCallCandidate(
    val contactId: Int,
    val name: String,
    val rawPhone: String,
    val normalizedPhone: String,
    val relationship: String,
    val priority: Int,
    val isSelected: Boolean,
    val status: EmergencyCallContactStatus = EmergencyCallContactStatus.READY,
    val statusDetail: String = "Ready to open system dialer (ACTION_DIAL)"
)

data class EmergencyCallingSessionSnapshot(
    val emergencyStatus: String,
    val triggerReason: String,
    val isSafeTestMode: Boolean = false,
    val activeIndex: Int = 0,
    val priorityOnly: Boolean = false,
    val hasSimCard: Boolean = true,
    val isAirplaneMode: Boolean = false,
    val hasTelephonyHardware: Boolean = true,
    val environmentWarning: String? = null,
    val isCancelled: Boolean = false,
    val candidates: List<EmergencyCallCandidate> = emptyList(),
    val updatedAtEpochMs: Long = System.currentTimeMillis()
) {
    val currentCandidate: EmergencyCallCandidate?
        get() = candidates.getOrNull(activeIndex)
    val hasNextCandidate: Boolean
        get() = !priorityOnly && (activeIndex + 1) < candidates.size
}

data class LocationSharingUiState(
    val isActive: Boolean = false,
    val sessionPublicId: String? = null,
    val trackingUrl: String? = null,
    val googleMapsUrl: String? = null,
    val reason: String = "",
    val intervalSeconds: Int = 10,
    val durationMinutes: Int = 60,
    val expiresAtEpochMs: Long = 0L,
    val lastSyncedAtEpochMs: Long = 0L,
    val isProvisionalOffline: Boolean = false,
    val warning: String? = null,
    val lastStatusLabel: String = "INACTIVE"
)

sealed class AssessmentUiState {
    object Idle : AssessmentUiState()
    object Loading : AssessmentUiState()
    data class Success(val isProvisional: Boolean, val timestamp: String) : AssessmentUiState()
    data class Error(val message: String) : AssessmentUiState()
    data class Unavailable(val reason: String) : AssessmentUiState()
}

/**
 * Process-wide reactive state holder observed by Compose UI and updated by background services.
 */
object GuardianState {
    private val _riskScore = MutableStateFlow(0.05)
    val riskScore: StateFlow<Double> = _riskScore

    private val _riskLevel = MutableStateFlow("NORMAL")
    val riskLevel: StateFlow<String> = _riskLevel

    private val _isAlerting = MutableStateFlow(false)
    val isAlerting: StateFlow<Boolean> = _isAlerting

    private val _isOnline = MutableStateFlow(true)
    val isOnline: StateFlow<Boolean> = _isOnline

    private val _queuedLocationPoints = MutableStateFlow(0)
    val queuedLocationPoints: StateFlow<Int> = _queuedLocationPoints

    private val _emergencyNotice = MutableStateFlow("SafeHer Shield Active")
    val emergencyNotice: StateFlow<String> = _emergencyNotice

    private val _lastLocation = MutableStateFlow<Pair<Double, Double>?>(null)
    val lastLocation: StateFlow<Pair<Double, Double>?> = _lastLocation

    private val _lastFixEpochMs = MutableStateFlow(0L)
    val lastFixEpochMs: StateFlow<Long> = _lastFixEpochMs

    private val _lastLocationAccuracyM = MutableStateFlow<Float?>(null)
    val lastLocationAccuracyM: StateFlow<Float?> = _lastLocationAccuracyM

    private val _lastLocationSpeedMps = MutableStateFlow(0.0)
    val lastLocationSpeedMps: StateFlow<Double> = _lastLocationSpeedMps

    private val _locationProviderStatus = MutableStateFlow("ACQUIRING")
    val locationProviderStatus: StateFlow<String> = _locationProviderStatus

    private val _locationSharing = MutableStateFlow(LocationSharingUiState())
    val locationSharing: StateFlow<LocationSharingUiState> = _locationSharing

    private val _activeSosAlertId = MutableStateFlow<Int?>(null)
    val activeSosAlertId: StateFlow<Int?> = _activeSosAlertId

    private val _userDisplayName = MutableStateFlow("SafeHer+ User")
    val userDisplayName: StateFlow<String> = _userDisplayName

    private val _emergencyDelivery = MutableStateFlow<EmergencyDeliverySnapshot?>(null)
    val emergencyDelivery: StateFlow<EmergencyDeliverySnapshot?> = _emergencyDelivery

    private val _emergencyCalling = MutableStateFlow<EmergencyCallingSessionSnapshot?>(null)
    val emergencyCalling: StateFlow<EmergencyCallingSessionSnapshot?> = _emergencyCalling

    private val _activeJourney = MutableStateFlow<LocalJourney?>(null)
    val activeJourney: StateFlow<LocalJourney?> = _activeJourney

    // New reactive fields for explainable scoring & state management
    private val _assessmentState = MutableStateFlow<AssessmentUiState>(AssessmentUiState.Idle)
    val assessmentState: StateFlow<AssessmentUiState> = _assessmentState

    private val _isProvisional = MutableStateFlow(false)
    val isProvisional: StateFlow<Boolean> = _isProvisional

    private val _assessmentExplanation = MutableStateFlow("Routine baseline activity detected.")
    val assessmentExplanation: StateFlow<String> = _assessmentExplanation

    private val _contributingFactors = MutableStateFlow<List<RiskFactor>>(emptyList())
    val contributingFactors: StateFlow<List<RiskFactor>> = _contributingFactors

    private val _dataQualityStatus = MutableStateFlow("COMPLETE")
    val dataQualityStatus: StateFlow<String> = _dataQualityStatus

    // Voice Distress Detection Reactive State (Opt-In, Configurable)
    private val _voiceDistressEnabled = MutableStateFlow(false)
    val voiceDistressEnabled: StateFlow<Boolean> = _voiceDistressEnabled

    private val _voiceSensitivity = MutableStateFlow("MEDIUM") // "LOW", "MEDIUM", "HIGH"
    val voiceSensitivity: StateFlow<String> = _voiceSensitivity

    private val _voiceTriggerAction = MutableStateFlow("CONFIRMATION") // "CONFIRMATION", "LOCAL_ALARM", "AUTO_SOS"
    val voiceTriggerAction: StateFlow<String> = _voiceTriggerAction

    private val _voiceKeywords = MutableStateFlow(
        listOf("save me", "help me", "help", "bachao", "emergency", "madad karo", "leave me alone")
    )
    val voiceKeywords: StateFlow<List<String>> = _voiceKeywords

    private val _voiceCooldownSeconds = MutableStateFlow(2)
    val voiceCooldownSeconds: StateFlow<Int> = _voiceCooldownSeconds

    private val _voiceMicStatus = MutableStateFlow("OFF") // "OFF", "LISTENING", "PROCESSING", "COOLDOWN", "ERROR_PERMISSION"
    val voiceMicStatus: StateFlow<String> = _voiceMicStatus

    private val _lastVoiceTriggerTimeMs = MutableStateFlow(0L)
    val lastVoiceTriggerTimeMs: StateFlow<Long> = _lastVoiceTriggerTimeMs

    private val _lastVoiceMatchText = MutableStateFlow("")
    val lastVoiceMatchText: StateFlow<String> = _lastVoiceMatchText

    fun updateLastLocation(
        lat: Double,
        lng: Double,
        accuracyM: Float? = null,
        speedMps: Double = 0.0,
        fixEpochMs: Long = System.currentTimeMillis()
    ) {
        _lastLocation.value = lat to lng
        _lastFixEpochMs.value = fixEpochMs
        _lastLocationAccuracyM.value = accuracyM
        _lastLocationSpeedMps.value = speedMps
        _locationProviderStatus.value = "OK"
    }

    fun setLocationProviderStatus(status: String) {
        _locationProviderStatus.value = status
    }

    fun updateLocationSharing(state: LocationSharingUiState) {
        _locationSharing.value = state
    }

    fun setActiveSosAlertId(id: Int?) {
        _activeSosAlertId.value = id
    }

    fun setUserDisplayName(name: String) {
        val clean = name.trim()
        if (clean.isNotEmpty()) _userDisplayName.value = clean
    }

    fun setEmergencyDelivery(snapshot: EmergencyDeliverySnapshot?) {
        _emergencyDelivery.value = snapshot
    }

    fun setEmergencyCalling(snapshot: EmergencyCallingSessionSnapshot?) {
        _emergencyCalling.value = snapshot
    }

    fun updateCallingCandidateStatus(
        contactId: Int,
        status: EmergencyCallContactStatus,
        detail: String
    ) {
        val cur = _emergencyCalling.value ?: return
        val updated = cur.candidates.map { cand ->
            if (cand.contactId == contactId) cand.copy(status = status, statusDetail = detail)
            else cand
        }
        _emergencyCalling.value = cur.copy(candidates = updated, updatedAtEpochMs = System.currentTimeMillis())
    }

    fun advanceCallingToNextContact(note: String = "No answer / proceeded to next priority contact") {
        val cur = _emergencyCalling.value ?: return
        if (cur.priorityOnly || cur.candidates.isEmpty()) return
        val curCand = cur.candidates.getOrNull(cur.activeIndex)
        val updated = cur.candidates.mapIndexed { idx, cand ->
            if (idx == cur.activeIndex && curCand != null &&
                (cand.status == EmergencyCallContactStatus.READY || cand.status == EmergencyCallContactStatus.DIALER_OPENED)
            ) {
                cand.copy(status = EmergencyCallContactStatus.SKIPPED_OR_NO_ANSWER, statusDetail = note)
            } else {
                cand
            }
        }
        val nextIdx = (cur.activeIndex + 1).coerceAtMost(updated.lastIndex)
        _emergencyCalling.value = cur.copy(
            candidates = updated,
            activeIndex = nextIdx,
            updatedAtEpochMs = System.currentTimeMillis()
        )
    }

    fun restartCallingQueue() {
        val cur = _emergencyCalling.value ?: return
        _emergencyCalling.value = cur.copy(
            activeIndex = 0,
            isCancelled = false,
            updatedAtEpochMs = System.currentTimeMillis()
        )
    }

    fun markCallingCancelled(detail: String = "Emergency calling cancelled by user confirmation") {
        val cur = _emergencyCalling.value ?: return
        val curCand = cur.candidates.getOrNull(cur.activeIndex)
        val updated = cur.candidates.map { cand ->
            if (curCand != null && cand.contactId == curCand.contactId &&
                (cand.status == EmergencyCallContactStatus.READY || cand.status == EmergencyCallContactStatus.DIALER_OPENED)
            ) {
                cand.copy(status = EmergencyCallContactStatus.CALL_CANCELLED_BY_USER, statusDetail = detail)
            } else {
                cand
            }
        }
        _emergencyCalling.value = cur.copy(
            emergencyStatus = "CALLING_CANCELLED",
            isCancelled = true,
            candidates = updated,
            updatedAtEpochMs = System.currentTimeMillis()
        )
    }

    fun updateContactDeliveryStatus(
        contactId: Int,
        status: ContactDeliveryChannelStatus,
        detail: String
    ) {
        val cur = _emergencyDelivery.value ?: return
        val now = System.currentTimeMillis()
        val updatedContacts = cur.contacts.map { row ->
            if (row.contactId == contactId) {
                row.copy(channelStatus = status, statusDetail = detail, updatedAtEpochMs = now)
            } else {
                row
            }
        }
        _emergencyDelivery.value = cur.copy(contacts = updatedContacts)
    }

    fun updateAllPendingContactsDeliveryStatus(
        status: ContactDeliveryChannelStatus,
        detail: String
    ) {
        val cur = _emergencyDelivery.value ?: return
        val now = System.currentTimeMillis()
        val updatedContacts = cur.contacts.map { row ->
            if (row.channelStatus != ContactDeliveryChannelStatus.USER_CONFIRMED_SENT) {
                row.copy(channelStatus = status, statusDetail = detail, updatedAtEpochMs = now)
            } else {
                row
            }
        }
        _emergencyDelivery.value = cur.copy(contacts = updatedContacts)
    }

    fun updateNetworkDeliveryStatus(
        networkState: NetworkDeliveryState,
        detail: String,
        remoteAlertId: Int? = null,
        incrementRetry: Boolean = false,
        updatedMessage: String? = null,
        updatedTrackingUrl: String? = null,
        updatedGoogleMapsUrl: String? = null
    ) {
        val cur = _emergencyDelivery.value ?: return
        _emergencyDelivery.value = cur.copy(
            remoteAlertId = remoteAlertId ?: cur.remoteAlertId,
            networkState = networkState,
            networkDetail = detail,
            retryCount = if (incrementRetry) cur.retryCount + 1 else cur.retryCount,
            formattedMessage = updatedMessage ?: cur.formattedMessage,
            trackingUrl = updatedTrackingUrl ?: cur.trackingUrl,
            googleMapsUrl = updatedGoogleMapsUrl ?: cur.googleMapsUrl
        )
    }

    fun updateRisk(score: Double, level: String = "NORMAL") {
        _riskScore.value = score
        _riskLevel.value = level
    }

    fun updateAssessmentSuccess(
        score: Double,
        level: String,
        factors: List<RiskFactor>,
        explanation: String,
        isProvisional: Boolean,
        dataQuality: String,
        timestamp: String
    ) {
        _riskScore.value = score
        _riskLevel.value = level
        _contributingFactors.value = factors
        _assessmentExplanation.value = explanation
        _isProvisional.value = isProvisional
        _dataQualityStatus.value = dataQuality
        _assessmentState.value = AssessmentUiState.Success(isProvisional, timestamp)
    }

    fun setAssessmentLoading() {
        _assessmentState.value = AssessmentUiState.Loading
    }

    fun setAssessmentError(message: String) {
        _assessmentState.value = AssessmentUiState.Error(message)
    }

    fun setAssessmentUnavailable(reason: String) {
        _assessmentState.value = AssessmentUiState.Unavailable(reason)
    }

    fun setAlerting(active: Boolean) { _isAlerting.value = active }

    fun setOnline(online: Boolean) { _isOnline.value = online }

    fun setQueuedPoints(count: Int) { _queuedLocationPoints.value = count }

    fun setEmergencyNotice(notice: String) { _emergencyNotice.value = notice }

    fun setActiveJourney(journey: LocalJourney?) { _activeJourney.value = journey }

    fun setVoiceDistressEnabled(enabled: Boolean) {
        _voiceDistressEnabled.value = enabled
        if (!enabled) _voiceMicStatus.value = "OFF"
    }

    fun setVoiceSensitivity(sensitivity: String) {
        _voiceSensitivity.value = sensitivity
    }

    fun setVoiceTriggerAction(action: String) {
        _voiceTriggerAction.value = action
    }

    fun setVoiceKeywords(keywords: List<String>) {
        _voiceKeywords.value = keywords
    }

    fun addVoiceKeyword(keyword: String) {
        val trimmed = keyword.trim().lowercase()
        if (trimmed.isNotEmpty() && !_voiceKeywords.value.contains(trimmed)) {
            _voiceKeywords.value = _voiceKeywords.value + trimmed
        }
    }

    fun removeVoiceKeyword(keyword: String) {
        _voiceKeywords.value = _voiceKeywords.value - keyword
    }

    fun setVoiceCooldownSeconds(seconds: Int) {
        _voiceCooldownSeconds.value = seconds
    }

    fun setVoiceMicStatus(status: String) {
        _voiceMicStatus.value = status
    }

    private val _countdownSecondsRemaining = MutableStateFlow(0)
    val countdownSecondsRemaining: StateFlow<Int> = _countdownSecondsRemaining

    private val _countdownTitle = MutableStateFlow("")
    val countdownTitle: StateFlow<String> = _countdownTitle

    private val _isSirenPlaying = MutableStateFlow(false)
    val isSirenPlaying: StateFlow<Boolean> = _isSirenPlaying

    fun setCountdownState(seconds: Int, title: String = "") {
        _countdownSecondsRemaining.value = seconds.coerceAtLeast(0)
        _countdownTitle.value = if (seconds > 0) title else ""
    }

    fun setSirenPlaying(playing: Boolean) {
        _isSirenPlaying.value = playing
    }

    fun recordVoiceTrigger(matchPhrase: String, epochMs: Long = System.currentTimeMillis()) {
        _lastVoiceTriggerTimeMs.value = epochMs
        _lastVoiceMatchText.value = matchPhrase
        _voiceMicStatus.value = "COOLDOWN"
    }

    fun resetVoiceCooldown() {
        _lastVoiceTriggerTimeMs.value = 0L
        if (_voiceDistressEnabled.value) {
            _voiceMicStatus.value = "LISTENING"
        }
    }

    // Optional Wearable Integration Reactive State
    private val _wearableConnection = MutableStateFlow("DISCONNECTED") // "DISCONNECTED", "CONNECTING", "CONNECTED", "LINK_LOST"
    val wearableConnection: StateFlow<String> = _wearableConnection

    private val _wearableDeviceId = MutableStateFlow<String?>(null)
    val wearableDeviceId: StateFlow<String?> = _wearableDeviceId

    private val _wearableHeartRate = MutableStateFlow<Int?>(null)
    val wearableHeartRate: StateFlow<Int?> = _wearableHeartRate

    private val _wearableBatteryPct = MutableStateFlow<Int?>(null)
    val wearableBatteryPct: StateFlow<Int?> = _wearableBatteryPct

    fun updateWearableConnection(state: Any, deviceId: String?) {
        _wearableConnection.value = state.toString()
        _wearableDeviceId.value = deviceId
        if (state.toString() == "DISCONNECTED" || state.toString() == "LINK_LOST") {
            _wearableHeartRate.value = null
        }
    }

    fun updateWearableHeartRate(heartRateBpm: Int) {
        _wearableHeartRate.value = heartRateBpm
    }

    fun updateWearableBattery(batteryPct: Int) {
        _wearableBatteryPct.value = batteryPct
    }
}
