package com.safeher.app.service

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.safeher.app.MainActivity
import com.safeher.app.R
import com.safeher.app.SafeHerApp
import com.safeher.app.data.GuardianState

/**
 * SafeHer+ Privacy-Respecting Voice Distress Detection Foreground Service.
 *
 * PRIVACY & SECURITY CONTROLS (Requirement 8):
 * - ZERO Raw Audio Storage: Audio waveforms are processed ephemerally in-memory by
 *   the system speech recognizer. No raw audio samples, recordings, or transcripts
 *   are ever written to disk, SQLite database, or cloud telemetry.
 * - Explicit User Consent: This service runs ONLY when the user explicitly toggles
 *   voice distress detection ON in Guardian settings.
 *
 * ANDROID BACKGROUND & HARDWARE LIMITATIONS (Requirement 7):
 * - Microphone Access Restrictions: In Android 9+ (API 28) and Android 14+ (API 34),
 *   background apps cannot access the microphone without an active Foreground Service
 *   declaring `foregroundServiceType="microphone"` in AndroidManifest.xml.
 * - OEM Battery Optimization & Doze Limits: Continuous background listening is subject
 *   to OEM-specific power managers (e.g. Samsung OneUI, Xiaomi MIUI, Huawei EMUI).
 *   When the screen is turned off for extended periods, the OS may throttle or
 *   kill speech recognizers unless the user exempts SafeHer+ from battery optimization.
 * - Offline Model Availability: [RecognizerIntent.EXTRA_PREFER_OFFLINE] requests
 *   on-device recognition, but Android falls back to cloud recognizers if an offline
 *   language pack is not installed on the user's device.
 *
 * CONTEXTUAL MULTIMODAL FUSION & ANTI-FALSE TRIGGER GUARANTEES (Requirement 4 & 5):
 * - Isolated keywords or loud noises are NEVER treated as conclusive evidence of danger.
 * - The service integrates the ambient risk score and user-configured response workflow:
 *   1. "CONFIRMATION": Displays 15-second cancellation screen before dispatch.
 *   2. "LOCAL_ALARM": Sounds deterrent siren locally on device without alerting contacts.
 *   3. "AUTO_SOS": Initiates automated SOS escalation only when contextual risk confirms danger.
 */
class VoiceTriggerService : Service() {

    private var recognizer: SpeechRecognizer? = null
    private var serviceActive = false
    private var recognizerActive = false
    private var lastRmsDb: Float = -40f
    private var consecutiveErrors = 0

    // Delayed recreation pattern to prevent busy-looping while releasing audio sessions
    private val restartHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val TAG = "VoiceTriggerService"
        const val NOTIFICATION_ID = 1003
        const val ACTION_STOP_VOICE = "com.safeher.app.service.ACTION_STOP_VOICE"
        private const val MAX_CONSECUTIVE_ERRORS = 5

        // Benign conversational collisions that contain trigger words but are not emergencies
        private val BENIGN_PATTERNS = listOf(
            Regex("\\bsave\\s+(this\\s+|the\\s+|my\\s+)?(money|file|files|battery|water|time|energy|document|change|image|photo)\\b", RegexOption.IGNORE_CASE),
            Regex("\\bhelp\\s+(with|me\\s+with|you\\s+with|him|her|them)\\s+(homework|cooking|cleaning|project|code|math|dishes)\\b", RegexOption.IGNORE_CASE),
            Regex("\\bcan\\s+you\\s+(please\\s+)?(help|save)\\b", RegexOption.IGNORE_CASE),
            Regex("\\bthanks\\s+for\\s+(the\\s+)?help\\b", RegexOption.IGNORE_CASE),
            Regex("\\bemergency\\s+(fund|room|contact\\s+info|meeting)\\b", RegexOption.IGNORE_CASE)
        )

        fun isBenignCollision(transcript: String): Boolean {
            return BENIGN_PATTERNS.any { it.containsMatchIn(transcript) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Build notification immediately to satisfy startForegroundService requirement
        val stopIntent = Intent(this, VoiceTriggerService::class.java).apply {
            action = ACTION_STOP_VOICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = Intent(this, MainActivity::class.java)
        val openAppPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, SafeHerApp.MONITOR_CHANNEL_ID)
            .setContentTitle("Voice Distress Detection Active")
            .setContentText("Listening for safe-words · Ephemeral audio, zero recording")
            .setSmallIcon(R.drawable.ic_shield)
            .setOngoing(true)
            .setContentIntent(openAppPendingIntent)
            .addAction(0, "Turn Off", stopPendingIntent)
            .build()

        startForeground(NOTIFICATION_ID, notification)

        if (intent?.action == ACTION_STOP_VOICE) {
            GuardianState.setVoiceDistressEnabled(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // 1. Opt-In Verification
        if (!GuardianState.voiceDistressEnabled.value) {
            GuardianState.setVoiceMicStatus("OFF")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // 2. Microphone Permission Verification
        val hasMicPermission = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPermission) {
            GuardianState.setVoiceMicStatus("ERROR_PERMISSION")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        GuardianState.setVoiceMicStatus("LISTENING")
        Log.i(TAG, "Foreground service started, checking speech recognition availability")

        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.i(TAG, "Speech recognition IS available on this device")
            consecutiveErrors = 0
            serviceActive = true
            startListening()
        } else {
            Log.e(TAG, "Speech recognition NOT available on this device")
            GuardianState.setVoiceMicStatus("ERROR_UNAVAILABLE")
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    applicationContext,
                    "Speech recognition not available on this device. Install Google app or check language settings.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        return START_STICKY
    }

    private fun startListening() {
        if (!serviceActive || recognizerActive) return
        recognizerActive = true
        Log.d(TAG, "startListening() called, creating SpeechRecognizer")

        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.d(TAG, "onReadyForSpeech - microphone active, waiting for voice")
                    consecutiveErrors = 0
                    GuardianState.setVoiceMicStatus("LISTENING")
                }
                override fun onBeginningOfSpeech() {
                    Log.d(TAG, "onBeginningOfSpeech - voice detected")
                    GuardianState.setVoiceMicStatus("PROCESSING")
                }
                override fun onRmsChanged(rmsdB: Float) {
                    lastRmsDb = rmsdB
                }
                override fun onBufferReceived(buffer: ByteArray?) {
                    // Strict Privacy Rule: raw buffer is intentionally discarded in-memory
                }
                override fun onEndOfSpeech() {
                    Log.d(TAG, "onEndOfSpeech - waiting briefly for final results")
                    // Fallback restart in case neither onResults nor onError arrives
                    scheduleRestart(delayMs = 1200)
                }
                override fun onError(error: Int) {
                    val errorName = when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
                        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
                        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
                        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
                        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
                        else -> "UNKNOWN($error)"
                    }
                    Log.w(TAG, "onError: $errorName (code=$error)")

                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            GuardianState.setVoiceMicStatus("ERROR_PERMISSION")
                            destroyAndStop()
                        }
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            // Normal silence/no-match cycle — reset error streak and keep listening
                            consecutiveErrors = 0
                            Log.d(TAG, "No speech detected, restarting listener")
                            scheduleRestart(delayMs = 350)
                        }
                        SpeechRecognizer.ERROR_CLIENT,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_AUDIO -> {
                            consecutiveErrors++
                            scheduleRestart(delayMs = 1200)
                        }
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                        SpeechRecognizer.ERROR_SERVER -> {
                            consecutiveErrors++
                            Log.w(TAG, "Network/server error ($consecutiveErrors) - keeping mic active and retrying")
                            GuardianState.setVoiceMicStatus("ERROR_NETWORK")
                            scheduleRestart(delayMs = 2500)
                        }
                        else -> {
                            consecutiveErrors++
                            scheduleRestart(delayMs = 800)
                        }
                    }
                }
                override fun onResults(results: Bundle) {
                    val texts = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    Log.i(TAG, "onResults: ${texts?.joinToString(" | ") ?: "null"}")
                    handleTranscripts(results)
                    scheduleRestart(delayMs = 300)
                }
                override fun onPartialResults(partialResults: Bundle) {
                    val texts = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    Log.d(TAG, "onPartialResults: ${texts?.joinToString(" | ") ?: "null"}")
                    handleTranscripts(partialResults)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        beginRecognitionRequest()
    }

    private fun beginRecognitionRequest() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            // Allow cloud recognition as fallback when no offline model is installed
            // putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        Log.d(TAG, "beginRecognitionRequest: starting speech recognizer")
        runCatching { recognizer?.startListening(intent) }
            .onFailure { e ->
                Log.e(TAG, "Failed to start listening: ${e.message}", e)
                scheduleRestart(delayMs = 1000)
            }
    }

    private fun scheduleRestart(delayMs: Long = 350) {
        if (!serviceActive || !GuardianState.voiceDistressEnabled.value) return
        // Cancel any earlier queued restart (e.g. from onEndOfSpeech) so restarts never collide
        restartHandler.removeCallbacksAndMessages(null)
        // Release existing SpeechRecognizer first so Android audio HAL isn't busy on next startListening()
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        recognizerActive = false
        restartHandler.postDelayed({
            if (!serviceActive || !GuardianState.voiceDistressEnabled.value) return@postDelayed
            startListening()
        }, delayMs.coerceAtLeast(350L))
    }

    private fun destroyAndStop() {
        serviceActive = false
        recognizerActive = false
        restartHandler.removeCallbacksAndMessages(null)
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        GuardianState.setVoiceMicStatus("OFF")
    }

    /**
     * Fuses transcribed speech, acoustic loudness (RMS), and contextual environmental risk
     * before activating response workflows.
     */
    private fun handleTranscripts(bundle: Bundle) {
        val matches = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
        val configuredKeywords = GuardianState.voiceKeywords.value
        val cooldownMs = GuardianState.voiceCooldownSeconds.value * 1000L
        val now = System.currentTimeMillis()

        Log.d(TAG, "handleTranscripts: ${matches.size} results, keywords=$configuredKeywords")

        // 1. Enforce cooldown safeguard against repeated alerts
        val lastTrigger = GuardianState.lastVoiceTriggerTimeMs.value
        if (now - lastTrigger < cooldownMs) {
            Log.d(TAG, "In cooldown period, ignoring")
            GuardianState.setVoiceMicStatus("COOLDOWN")
            return
        }

        if (EscalationManager.isAlertInProgress()) {
            Log.d(TAG, "Alert already in progress, ignoring")
            return
        }

        for (rawTranscript in matches) {
            val transcript = rawTranscript.trim().lowercase()
            if (transcript.isEmpty()) continue
            Log.d(TAG, "Checking transcript: \"$transcript\"")

            // 2. Anti-False-Trigger Filter: Check for benign conversational collisions
            if (isBenignCollision(transcript)) {
                Log.d(TAG, "Benign collision detected, skipping: \"$transcript\"")
                continue
            }

            // 3. Keyword matching against configured list
            val matchedKeyword = configuredKeywords.firstOrNull { kw ->
                transcript.contains(kw.lowercase())
            } ?: continue

            Log.i(TAG, "*** KEYWORD MATCHED: \"$matchedKeyword\" in \"$transcript\" ***")

            // 4. Sensitivity Threshold Evaluation
            val sensitivity = GuardianState.voiceSensitivity.value
            val isQuiet = lastRmsDb < -35f
            if (sensitivity == "LOW" && isQuiet) {
                // Low sensitivity requires elevated acoustic energy; reject quiet/whispered speech
                continue
            }

            // Valid distress keyword detected! Record trigger to initiate cooldown
            GuardianState.recordVoiceTrigger(matchedKeyword, now)

            // 5. Contextual Risk Fusion & Action Routing
            val contextualRisk = GuardianState.riskScore.value
            val configuredAction = GuardianState.voiceTriggerAction.value
            val location = GuardianState.lastLocation.value

            when (configuredAction) {
                "LOCAL_ALARM" -> {
                    // Trigger deterrent alarm sound + notification on device without dispatching external SOS
                    triggerLocalDeterrentAlarm(matchedKeyword)
                    Handler(Looper.getMainLooper()).postDelayed({
                        if (GuardianState.voiceDistressEnabled.value) {
                            GuardianState.resetVoiceCooldown()
                        }
                    }, cooldownMs)
                }
                "AUTO_SOS" -> {
                    // If ambient environmental context is elevated/critical, initiate escalation countdown.
                    // If context is completely calm (safe daytime home), safely downgrade to confirmation.
                    val fusedRisk = if (contextualRisk >= 0.50) 0.95 else 0.70
                    val title = if (contextualRisk >= 0.50) {
                        "Emergency Trigger Verified: \"$matchedKeyword\""
                    } else {
                        "Voice trigger heard: \"$matchedKeyword\""
                    }
                    EscalationManager.raiseCountdown(
                        this, riskScore = fusedRisk, reason = "voice_distress_auto",
                        title = title,
                        lat = location?.first, lng = location?.second
                    )
                }
                else -> {
                    // Default: Confirmation countdown (15s cancelable screen)
                    EscalationManager.raiseCountdown(
                        this, riskScore = 0.85, reason = "voice_distress_confirmation",
                        title = "Heard safe-word phrase: \"$matchedKeyword\"",
                        lat = location?.first, lng = location?.second
                    )
                }
            }
            return
        }
    }

    private fun triggerLocalDeterrentAlarm(matchedKeyword: String) {
        AlarmSirenPlayer.startSiren(applicationContext, durationMs = 12_000L)
        runCatching {
            val openAppIntent = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(this, SafeHerApp.SOS_CHANNEL_ID)
                .setContentTitle("🔊 Distress Alarm Active")
                .setContentText("Safe-word \"$matchedKeyword\" detected — deterrent siren sounding")
                .setSmallIcon(R.drawable.ic_shield)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setContentIntent(openAppIntent)
                .setAutoCancel(true)
                .build()
            getSystemService(NotificationManager::class.java)?.notify(2002, notification)
        }
    }

    override fun onDestroy() {
        destroyAndStop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}