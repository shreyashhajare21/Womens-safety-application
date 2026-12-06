package com.safeher.app.wearable

/**
 * Result of wearable event validation.
 */
sealed class ValidationResult {
    object Valid : ValidationResult()
    data class Invalid(val reason: String) : ValidationResult()
}

/**
 * Dedicated validator enforcing timestamp freshness, data quality,
 * and physical boundary checks for wearable signals.
 */
object WearableEventValidator {

    /** Maximum allowed clock drift into the future (15 seconds). */
    const val MAX_FUTURE_SKEW_MS = 15_000L

    /** Maximum age allowed for live emergency SOS events (2 minutes). */
    const val MAX_STALE_EMERGENCY_MS = 120_000L

    /** Maximum age allowed for motion telemetry samples (30 seconds). */
    const val MAX_STALE_TELEMETRY_MS = 30_000L

    /** Plausible upper bound for wearable acceleration (~15G). */
    const val MAX_PLAUSIBLE_ACCEL_MPS2 = 150.0f

    /** Plausible upper bound for wearable rotational velocity (~8 rev/s). */
    const val MAX_PLAUSIBLE_GYRO_RAD_S = 50.0f

    /** Physiological human heart rate bounds (bpm). */
    const val MIN_PLAUSIBLE_HEART_RATE_BPM = 30
    const val MAX_PLAUSIBLE_HEART_RATE_BPM = 240

    /**
     * Validates timestamp freshness against clock skew and stale buffering.
     */
    fun validateTimestamp(
        timestampEpochMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
        isEmergencyEvent: Boolean
    ): ValidationResult {
        if (timestampEpochMs <= 0L) {
            return ValidationResult.Invalid("Timestamp is non-positive or missing: $timestampEpochMs")
        }

        // Check for future clock skew
        val driftIntoFuture = timestampEpochMs - nowEpochMs
        if (driftIntoFuture > MAX_FUTURE_SKEW_MS) {
            return ValidationResult.Invalid(
                "Event timestamp is too far in the future ($driftIntoFuture ms ahead of phone clock). Rejected as invalid clock skew."
            )
        }

        // Check for stale timestamp
        val eventAge = nowEpochMs - timestampEpochMs
        val maxAllowedAge = if (isEmergencyEvent) MAX_STALE_EMERGENCY_MS else MAX_STALE_TELEMETRY_MS

        if (eventAge > maxAllowedAge) {
            return ValidationResult.Invalid(
                "Event is stale (age: $eventAge ms, maximum allowed: $maxAllowedAge ms). Rejected to prevent delayed alert storms."
            )
        }

        return ValidationResult.Valid
    }

    /**
     * Validates physical feasibility and sensor data quality of motion samples.
     */
    fun validateMotionSample(sample: WearableMotionSample): ValidationResult {
        val accel = sample.accelMagnitudeMps2
        if (accel.isNaN() || accel.isInfinite() || accel < 0.0f) {
            return ValidationResult.Invalid("Corrupt acceleration value: $accel m/s^2")
        }
        if (accel > MAX_PLAUSIBLE_ACCEL_MPS2) {
            return ValidationResult.Invalid(
                "Acceleration magnitude $accel m/s^2 exceeds physical limits ($MAX_PLAUSIBLE_ACCEL_MPS2 m/s^2)"
            )
        }

        sample.gyroMagnitudeRadSec?.let { gyro ->
            if (gyro.isNaN() || gyro.isInfinite() || gyro < 0.0f || gyro > MAX_PLAUSIBLE_GYRO_RAD_S) {
                return ValidationResult.Invalid("Unrealistic gyroscope reading: $gyro rad/s")
            }
        }

        sample.heartRateBpm?.let { hr ->
            if (hr < MIN_PLAUSIBLE_HEART_RATE_BPM || hr > MAX_PLAUSIBLE_HEART_RATE_BPM) {
                return ValidationResult.Invalid("Heart rate $hr bpm outside plausible range [30, 240]")
            }
        }

        sample.stepCadenceHz?.let { cadence ->
            if (cadence.isNaN() || cadence.isInfinite() || cadence < 0.0f || cadence > 5.0f) {
                return ValidationResult.Invalid("Pedometer cadence $cadence Hz outside plausible human walking/running rate")
            }
        }

        return ValidationResult.Valid
    }

    /**
     * Comprehensive validation of a WearableEvent envelope.
     */
    fun validateEvent(
        event: WearableEvent,
        nowEpochMs: Long = System.currentTimeMillis()
    ): ValidationResult {
        if (event.deviceId.isBlank()) {
            return ValidationResult.Invalid("Missing wearable device ID")
        }
        if (event.eventId.isBlank()) {
            return ValidationResult.Invalid("Missing event ID")
        }

        val isEmergency = event.eventType == WearableEventType.EMERGENCY_TRIGGER
        val timeRes = validateTimestamp(event.timestampEpochMs, nowEpochMs, isEmergency)
        if (timeRes is ValidationResult.Invalid) {
            return timeRes
        }

        if (event.eventType == WearableEventType.MOTION_TELEMETRY) {
            val motion = event.motionSample
                ?: return ValidationResult.Invalid("MOTION_TELEMETRY event missing motion sample")
            val motionRes = validateMotionSample(motion)
            if (motionRes is ValidationResult.Invalid) {
                return motionRes
            }
        }

        return ValidationResult.Valid
    }
}

