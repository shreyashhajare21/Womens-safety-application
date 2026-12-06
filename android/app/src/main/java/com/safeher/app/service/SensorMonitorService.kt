package com.safeher.app.service

import android.app.Service
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.safeher.app.R
import com.safeher.app.SafeHerApp
import com.safeher.app.data.GuardianState
import com.safeher.app.network.RiskContextRequest
import com.safeher.app.network.SensorReadingRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import com.safeher.app.risk.OfflineRiskEvaluator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Battery-optimized, context-aware sensor monitor.
 *
 * Optimizations:
 * 1. Efficient sensor sampling: uses SENSOR_DELAY_UI during journeys/vigilance and
 *    SENSOR_DELAY_NORMAL when idle/battery-saver.
 * 2. Unnecessary model inference avoidance: gates ML inferences on significant motion
 *    deltas (impact, fall, jerk > threshold) or state transitions rather than fixed 800ms loops.
 * 3. Fallback on backend downtime / offline: falls back to local on-device rules and queues records.
 * 4. Correct lifecycle cleanup: unregisters all listeners in onDestroy().
 */
class SensorMonitorService : Service(), SensorEventListener {

    private lateinit var sensorManager: SensorManager
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var lastAccelMag = 9.8
    private var lastGyroMag = 0.0
    private var freeFallStartedAt: Long? = null
    private var impactDetectedAt: Long? = null
    private var stillSinceMs: Long = System.currentTimeMillis()

    // Inference throttling state
    private var lastAnalysisAt = 0L
    private var lastAnalyzedMag = 9.8
    @Volatile private var activeSensorDelay = SensorManager.SENSOR_DELAY_UI

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(SensorManager::class.java)

        // Observe state changes to adapt sensor sampling rate
        scope.launch {
            combine(
                GuardianState.activeJourney,
                GuardianState.riskLevel,
                GuardianState.isAlerting
            ) { _, _, _ -> Unit }.collect {
                adaptSensorSampling()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = NotificationCompat.Builder(this, SafeHerApp.MONITOR_CHANNEL_ID)
            .setContentTitle("Fall & threat monitoring active")
            .setContentText("Energy-efficient situational awareness active")
            .setSmallIcon(R.drawable.ic_shield)
            .setOngoing(true)
            .build()
        startForeground(1002, notification)

        registerSensors(SensorManager.SENSOR_DELAY_UI)
        return START_STICKY
    }

    private fun registerSensors(delay: Int) {
        sensorManager.unregisterListener(this)
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, delay)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, delay)
        }
        activeSensorDelay = delay
    }

    private fun adaptSensorSampling() {
        val powerManager = getSystemService(PowerManager::class.java)
        val isPowerSave = powerManager?.isPowerSaveMode ?: false

        val activeJ = GuardianState.activeJourney.value
        val isDeviated = activeJ?.status?.equals("alerted", ignoreCase = true) == true
        val isAlerting = GuardianState.isAlerting.value
        val riskLevel = GuardianState.riskLevel.value

        val config = AdaptiveMonitoringPolicy.computeConfig(
            hasActiveJourney = activeJ != null,
            isRouteDeviated = isDeviated,
            isAlertingOrEmergency = isAlerting,
            riskLevel = riskLevel,
            isPowerSaveMode = isPowerSave
        )

        if (config.sensorDelay != activeSensorDelay) {
            registerSensors(config.sensorDelay)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val (x, y, z) = event.values
                val mag = sqrt((x * x + y * y + z * z).toDouble())
                val jerk = abs(mag - lastAccelMag)
                lastAccelMag = mag
                runFallStateMachine(mag, now)

                if (mag > 2.5) stillSinceMs = now // any real motion resets the stillness clock

                // Evaluate whether model inference is warranted
                val localFallSignal = impactDetectedAt != null && (now - impactDetectedAt!!) < 5000
                val deltaFromLast = abs(mag - lastAnalyzedMag)

                val powerManager = getSystemService(PowerManager::class.java)
                val isPowerSave = powerManager?.isPowerSaveMode ?: false
                val activeJ = GuardianState.activeJourney.value
                val isDeviated = activeJ?.status?.equals("alerted", ignoreCase = true) == true
                val isAlerting = GuardianState.isAlerting.value
                val riskLevel = GuardianState.riskLevel.value

                val config = AdaptiveMonitoringPolicy.computeConfig(
                    hasActiveJourney = activeJ != null,
                    isRouteDeviated = isDeviated,
                    isAlertingOrEmergency = isAlerting,
                    riskLevel = riskLevel,
                    isPowerSaveMode = isPowerSave
                )

                val timeSinceLast = now - lastAnalysisAt
                val shouldTriggerImmediate = localFallSignal || jerk > 7.0 || mag < 2.0
                val shouldTriggerPeriodic = timeSinceLast > config.minInferenceIntervalMs && deltaFromLast > config.motionDeltaThreshold
                val shouldTriggerHeartbeat = timeSinceLast > (config.minInferenceIntervalMs * 2)

                if (shouldTriggerImmediate || shouldTriggerPeriodic || shouldTriggerHeartbeat) {
                    lastAnalysisAt = now
                    lastAnalyzedMag = mag
                    val stationarySeconds = (now - stillSinceMs) / 1000.0
                    analyze(mag, jerk, lastGyroMag, stationarySeconds, localFallSignal)
                }
            }
            Sensor.TYPE_GYROSCOPE -> {
                val (x, y, z) = event.values
                lastGyroMag = sqrt((x * x + y * y + z * z).toDouble())
            }
        }
    }

    /**
     * Classic 3-phase fall detection heuristic:
     * Free fall (< 2.0 m/s^2) followed by sharp impact spike (> 20.0 m/s^2)
     */
    private fun runFallStateMachine(mag: Double, now: Long) {
        if (mag < 2.0) {
            if (freeFallStartedAt == null) freeFallStartedAt = now
        } else {
            val fellRecently = freeFallStartedAt != null && (now - freeFallStartedAt!!) in 100..1000
            if (fellRecently && mag > 20.0) impactDetectedAt = now
            freeFallStartedAt = null
        }
    }

    private fun analyze(
        accelMag: Double,
        jerk: Double,
        gyroMag: Double,
        stationarySeconds: Double,
        localFallSignal: Boolean
    ) {
        if (EscalationManager.isAlertInProgress()) return

        scope.launch {
            GuardianState.setAssessmentLoading()
            val location = GuardianState.lastLocation.value
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

            if (location == null) {
                GuardianState.setAssessmentUnavailable("GPS location unavailable or fix pending")
                return@launch
            }

            val result = runCatching {
                RetrofitClient.api.assessRisk(
                    Session.bearer,
                    RiskContextRequest(
                        lat = location.first,
                        lng = location.second,
                        hour = hour,
                        stationary_seconds = stationarySeconds,
                        sensor = SensorReadingRequest(accelMag, jerk, gyroMag, step_freq = 1.5)
                    )
                )
            }.getOrNull()

            if (result != null) {
                // Server ML assessment succeeded
                val ts = result.assessment_timestamp ?: java.text.SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss'Z'",
                    java.util.Locale.US
                ).format(java.util.Date())
                GuardianState.updateAssessmentSuccess(
                    score = result.risk_score,
                    level = result.risk_level,
                    factors = result.factors,
                    explanation = result.explanation,
                    isProvisional = false,
                    dataQuality = result.data_quality?.status ?: "COMPLETE",
                    timestamp = ts
                )
            } else {
                // Backend downtime or network failure: fall back to validated local on-device rules
                val offlineEval = runCatching {
                    OfflineRiskEvaluator.evaluate(
                        lat = location.first,
                        lng = location.second,
                        accelMag = accelMag.toFloat(),
                        stationarySeconds = stationarySeconds.toFloat(),
                        hour = hour
                    )
                }.getOrNull()

                if (offlineEval != null) {
                    // Cache local assessment into Room with PENDING status for post-reconnect sync
                    runCatching {
                        com.safeher.app.data.AppDatabase.getInstance(applicationContext)
                            .riskAssessmentDao()
                            .insert(offlineEval.localAssessment)
                    }

                    val offlineFactors = offlineEval.factors.map { (k, v) ->
                        com.safeher.app.network.RiskFactor(
                            name = k.replace('_', ' ').replaceFirstChar { it.uppercase() },
                            value = v.toDouble(),
                            level = OfflineRiskEvaluator.levelFromScore(v)
                        )
                    }

                    GuardianState.updateAssessmentSuccess(
                        score = offlineEval.score.toDouble(),
                        level = offlineEval.level,
                        factors = offlineFactors,
                        explanation = "${offlineEval.explanation} (Evaluated on-device via cached rules)",
                        isProvisional = true,
                        dataQuality = "OFFLINE_PROVISIONAL",
                        timestamp = System.currentTimeMillis().toString()
                    )
                } else {
                    GuardianState.setAssessmentError("Risk assessment unavailable (network error & offline fallback failed)")
                }
            }

            val shouldEscalate = result?.should_escalate == true || (localFallSignal && stationarySeconds > 8)
            if (shouldEscalate) {
                val riskScore = result?.risk_score ?: 0.85
                val reason = if (result != null) "risk_engine" else "fall_detected_offline"
                EscalationManager.raiseCountdown(
                    this@SensorMonitorService, riskScore, reason,
                    title = "Possible fall detected",
                    lat = location.first, lng = location.second
                )
                impactDetectedAt = null
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        sensorManager.unregisterListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
