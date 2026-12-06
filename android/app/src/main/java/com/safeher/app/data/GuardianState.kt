package com.safeher.app.data

import com.safeher.app.network.RiskFactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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

    private val _voiceCooldownSeconds = MutableStateFlow(12)
    val voiceCooldownSeconds: StateFlow<Int> = _voiceCooldownSeconds

    private val _voiceMicStatus = MutableStateFlow("OFF") // "OFF", "LISTENING", "PROCESSING", "COOLDOWN", "ERROR_PERMISSION"
    val voiceMicStatus: StateFlow<String> = _voiceMicStatus

    private val _lastVoiceTriggerTimeMs = MutableStateFlow(0L)
    val lastVoiceTriggerTimeMs: StateFlow<Long> = _lastVoiceTriggerTimeMs

    private val _lastVoiceMatchText = MutableStateFlow("")
    val lastVoiceMatchText: StateFlow<String> = _lastVoiceMatchText

    fun updateLastLocation(lat: Double, lng: Double) {
        _lastLocation.value = lat to lng
        _lastFixEpochMs.value = System.currentTimeMillis()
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
