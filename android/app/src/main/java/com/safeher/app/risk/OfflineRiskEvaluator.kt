package com.safeher.app.risk

import com.safeher.app.data.LocalRiskAssessment
import com.safeher.app.data.LocalRiskZone
import com.safeher.app.data.SyncStatus
import java.util.Calendar
import java.util.UUID
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class RiskEvaluationResult(
    val score: Float,
    val level: String,
    val category: String = "LOW",
    val factors: Map<String, Float>,
    val explanation: String,
    val shouldEscalate: Boolean,
    val localAssessment: LocalRiskAssessment,
    val safetyDisclaimer: String = "Safety Notice: A high risk score indicates an elevated statistical hazard level, NOT proof that an emergency or assault has occurred."
)

object OfflineRiskEvaluator {

    fun haversineM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6371000.0
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dphi = Math.toRadians(lat2 - lat1)
        val dlmb = Math.toRadians(lng2 - lng1)
        val a = sin(dphi / 2) * sin(dphi / 2) +
                cos(p1) * cos(p2) * sin(dlmb / 2) * sin(dlmb / 2)
        return 2 * r * asin(sqrt(a))
    }

    fun levelFromScore(score: Float): String = when {
        score < 0.20f -> "NORMAL"
        score < 0.40f -> "SLIGHTLY_UNUSUAL"
        score < 0.60f -> "ELEVATED_RISK"
        score < 0.80f -> "HIGH_RISK"
        else -> "CRITICAL"
    }

    fun categoryFromScore(score: Float): String = when {
        score < 0.35f -> "LOW"
        score < 0.65f -> "MODERATE"
        score < 0.85f -> "HIGH"
        else -> "CRITICAL"
    }

    /**
     * Client-side 5-factor deterministic risk engine. Zero external network/API dependencies.
     * Incorporates permission gating and anti-double-counting guarantees offline.
     */
    fun evaluate(
        lat: Double,
        lng: Double,
        speedMps: Float = 0f,
        accelMag: Float = 9.8f,
        stationarySeconds: Float = 0f,
        cachedRiskZones: List<LocalRiskZone> = emptyList(),
        hour: Int? = null,
        isDeviatedFromRoute: Boolean = false,
        deviationDistanceM: Double = 0.0,
        isNearFrequentSafePlace: Boolean = false,
        voiceDistressDetected: Boolean = false,
        voiceDistressConfidence: Float = 0.0f,
        voicePhrase: String? = null,
        hasLocationPermission: Boolean = true,
        hasMotionPermission: Boolean = true,
        hasAudioPermission: Boolean = true
    ): RiskEvaluationResult {
        val currentHour = hour ?: Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

        // 1. Time-of-day risk factor (0.0 to 1.0)
        val timeRisk = when (currentHour) {
            in 0..4 -> 0.85f   // Midnight to 4am: high vulnerability
            in 22..23 -> 0.60f  // Late evening
            in 5..6 -> 0.35f   // Early dawn
            in 20..21 -> 0.30f  // Dusk
            else -> 0.10f      // Daytime
        }

        // 2. Location risk factor based on cached risk zones (if location permitted)
        var locRisk = 0.0f
        var nearestZoneLabel: String? = null
        if (hasLocationPermission) {
            for (zone in cachedRiskZones) {
                val dist = haversineM(lat, lng, zone.lat, zone.lng)
                if (dist <= zone.radiusM) {
                    // Inside danger zone
                    val factor = (1.0 - (dist / (zone.radiusM * 1.2))).toFloat().coerceIn(0.5f, 1.0f)
                    val zRisk = zone.riskScore * factor
                    if (zRisk > locRisk) {
                        locRisk = zRisk
                        nearestZoneLabel = zone.label
                    }
                } else if (dist <= zone.radiusM * 2.0) {
                    // Proximity zone buffer
                    val zRisk = (zone.riskScore * 0.4f)
                    if (zRisk > locRisk) {
                        locRisk = zRisk
                        nearestZoneLabel = "${zone.label} (nearby)"
                    }
                }
            }
            if (isNearFrequentSafePlace) {
                locRisk = (locRisk * 0.4f).coerceAtLeast(0.0f)
            }
        }

        // 3. Movement & sensor anomaly factor (if motion permitted)
        var movementRisk = 0.0f
        if (hasMotionPermission) {
            if (stationarySeconds > 300f && timeRisk > 0.4f) {
                // Unusually long stationary state late at night
                movementRisk += 0.45f
            }
            // Sudden high acceleration or impact (fall or struggle)
            if (accelMag > 25.0f || accelMag < 3.0f) {
                movementRisk += 0.85f
            }
            // Fast running context late at night
            if (speedMps > 4.5f && speedMps < 12.0f && timeRisk > 0.5f) {
                movementRisk += 0.35f
            }
            movementRisk = movementRisk.coerceIn(0.0f, 1.0f)
        }

        // 4. Behavioral baseline factor
        val behaviorRisk = if (timeRisk > 0.5f && !isNearFrequentSafePlace) 0.40f else 0.10f

        // 5. Route deviation factor (if journey active and location permitted)
        val routeRisk = if (isDeviatedFromRoute && hasLocationPermission) {
            when {
                deviationDistanceM > 500 -> 0.90f
                deviationDistanceM > 250 -> 0.65f
                else -> 0.40f
            }
        } else {
            0.0f
        }

        // Weighted aggregation
        var totalScore = if (isDeviatedFromRoute && hasLocationPermission) {
            (0.25f * movementRisk) + (0.25f * locRisk) + (0.15f * timeRisk) + (0.10f * behaviorRisk) + (0.25f * routeRisk)
        } else {
            (0.30f * movementRisk) + (0.35f * locRisk) + (0.20f * timeRisk) + (0.15f * behaviorRisk)
        }.coerceIn(0.0f, 1.0f)

        // Multimodal contextual voice fusion (if audio permitted)
        val effectiveVoiceDetected = voiceDistressDetected && hasAudioPermission
        val effectiveVoiceConfidence = if (hasAudioPermission) voiceDistressConfidence else 0.0f

        if (effectiveVoiceDetected && effectiveVoiceConfidence >= 0.50f) {
            if (totalScore >= 0.35f) {
                totalScore = maxOf(totalScore, 0.90f)
            } else {
                totalScore = maxOf(totalScore, 0.65f)
            }
        }

        val level = levelFromScore(totalScore)
        val category = categoryFromScore(totalScore)
        val shouldEscalate = totalScore >= 0.70f || movementRisk >= 0.80f || (effectiveVoiceDetected && effectiveVoiceConfidence >= 0.80f && totalScore >= 0.50f)

        val explanationParts = mutableListOf<String>()
        if (!hasLocationPermission) explanationParts.add("Location permission omitted; spatial hazard neutral")
        if (!hasMotionPermission) explanationParts.add("Motion permission omitted; sensor hazard neutral")
        if (timeRisk > 0.5f) explanationParts.add("Late night hour ($currentHour:00)")
        if (locRisk > 0.3f) explanationParts.add("Near risk zone: ${nearestZoneLabel ?: "Reported hazard area"}")
        if (movementRisk > 0.3f) explanationParts.add("Unusual motion/impact pattern detected")
        if (isDeviatedFromRoute && hasLocationPermission) explanationParts.add("Deviated ${deviationDistanceM.toInt()}m from intended route")
        if (isNearFrequentSafePlace && hasLocationPermission) explanationParts.add("Near verified safe place")
        if (effectiveVoiceDetected) {
            val kw = voicePhrase ?: "distress keyword"
            if (totalScore >= 0.80f) {
                explanationParts.add("Distress phrase '$kw' corroborated by environmental threat")
            } else {
                explanationParts.add("Distress phrase '$kw' detected (confirmation recommended)")
            }
        }

        val explanation = if (explanationParts.isEmpty()) {
            "Routine baseline activity detected."
        } else {
            explanationParts.joinToString("; ")
        }

        val factorsMap = mutableMapOf(
            "movement_anomaly" to movementRisk,
            "location_risk" to locRisk,
            "time_of_day" to timeRisk,
            "behavior_deviation" to behaviorRisk,
            "route_deviation" to routeRisk
        )
        if (effectiveVoiceDetected) {
            factorsMap["voice_distress"] = effectiveVoiceConfidence
        }

        val factorsJson = buildString {
            append("{")
            append(factorsMap.entries.joinToString(",") { "\"${it.key}\":${String.format(java.util.Locale.US, "%.2f", it.value)}" })
            append("}")
        }

        val localAssessment = LocalRiskAssessment(
            clientId = UUID.randomUUID().toString(),
            lat = lat,
            lng = lng,
            hour = currentHour,
            riskScore = totalScore,
            riskLevel = level,
            factorsJson = factorsJson,
            timestamp = System.currentTimeMillis(),
            syncStatus = SyncStatus.PENDING
        )

        return RiskEvaluationResult(
            score = totalScore,
            level = level,
            category = category,
            factors = factorsMap,
            explanation = explanation,
            shouldEscalate = shouldEscalate,
            localAssessment = localAssessment
        )
    }
}
