package com.safeher.app.risk

import com.google.gson.Gson
import com.safeher.app.data.AssessmentUiState
import com.safeher.app.data.GuardianState
import com.safeher.app.network.DataQualityDto
import com.safeher.app.network.RiskAssessmentResponse
import com.safeher.app.network.RiskFactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RiskAssessmentIntegrationTest {

    private val gson = Gson()

    @Before
    fun setUp() {
        GuardianState.setAlerting(false)
        GuardianState.updateRisk(0.05, "NORMAL")
    }

    @Test
    fun testRiskAssessmentResponseJsonDeserialization() {
        val json = """
        {
            "risk_score": 0.58,
            "risk_level": "ELEVATED",
            "factors": [
                {"name": "movement_anomaly", "value": 0.72, "level": "HIGH"},
                {"name": "location_risk", "value": 0.45, "level": "MEDIUM"},
                {"name": "unusual_time", "value": 0.30, "level": "LOW"},
                {"name": "route_deviation", "value": 0.60, "level": "HIGH"},
                {"name": "prolonged_inactivity", "value": 0.10, "level": "LOW"}
            ],
            "should_escalate": true,
            "countdown_seconds": 15,
            "explanation": "Elevated risk detected. Primary drivers: movement anomaly (0.72), route deviation (0.60).",
            "mitigating_factors": ["Near frequent safe place"],
            "escalating_factors": ["High movement anomaly", "Off designated route"],
            "assessment_timestamp": "2026-10-20T08:50:00Z",
            "data_quality": {
                "status": "VALID",
                "confidence_score": 0.95,
                "missing_fields": [],
                "stale_fields": [],
                "notes": ["Telemetry latency normal"]
            }
        }
        """.trimIndent()

        val response = gson.fromJson(json, RiskAssessmentResponse::class.java)

        assertEquals("ELEVATED", response.risk_level)
        assertEquals(0.58, response.risk_score, 0.001)
        assertTrue(response.should_escalate)
        assertEquals(15, response.countdown_seconds)
        assertEquals(5, response.factors.size)
        assertEquals("movement_anomaly", response.factors[0].name)
        assertEquals(0.72, response.factors[0].value, 0.001)
        assertEquals("HIGH", response.factors[0].level)
        assertEquals("2026-10-20T08:50:00Z", response.assessment_timestamp)
        assertEquals("Elevated risk detected. Primary drivers: movement anomaly (0.72), route deviation (0.60).", response.explanation)

        assertNotNull(response.data_quality)
        assertEquals("VALID", response.data_quality!!.status)
        assertEquals(0.95, response.data_quality!!.confidence_score, 0.001)
        assertEquals(1, response.mitigating_factors.size)
        assertEquals(2, response.escalating_factors.size)
    }

    @Test
    fun testGuardianStateSuccessUpdatesUiAndPreservesSosSafetyRule() {
        val serverFactors = listOf(
            RiskFactor("movement_anomaly", 0.90, "CRITICAL"),
            RiskFactor("location_risk", 0.85, "HIGH"),
            RiskFactor("unusual_time", 0.40, "LOW")
        )

        // Set Loading state
        GuardianState.setAssessmentLoading()
        assertEquals(AssessmentUiState.Loading, GuardianState.assessmentState.value)

        // Update state with server ML prediction
        GuardianState.updateAssessmentSuccess(
            score = 0.88,
            level = "CRITICAL",
            factors = serverFactors,
            explanation = "Critical anomaly detected in high-risk zone.",
            isProvisional = false,
            dataQuality = "Data Quality: VALID (Confidence: 100%)",
            timestamp = "2026-10-20T08:55:00Z"
        )

        // Verify UI states
        assertEquals(AssessmentUiState.Success(false, "2026-10-20T08:55:00Z"), GuardianState.assessmentState.value)
        assertEquals("CRITICAL", GuardianState.riskLevel.value)
        assertEquals(0.88, GuardianState.riskScore.value, 0.001)
        assertFalse("Server assessment must not be marked provisional", GuardianState.isProvisional.value)
        assertEquals("Critical anomaly detected in high-risk zone.", GuardianState.assessmentExplanation.value)
        assertEquals(3, GuardianState.contributingFactors.value.size)

        // Safety Policy Verification:
        // A risk assessment result cannot independently trigger SOS without explicit user authorization or safety policy rule.
        assertFalse("High/Critical risk must not auto-trigger SOS without safety rule authorization", GuardianState.isAlerting.value)
    }

    @Test
    fun testGuardianStateOfflineFallbackFlagsProvisionalResult() {
        // Given network failure, evaluate locally using OfflineRiskEvaluator
        val offlineResult = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            hour = 23,
            isDeviatedFromRoute = true,
            deviationDistanceM = 350.0
        )

        val offlineFactors = offlineResult.factors.map { (name, weight) ->
            RiskFactor(
                name = name,
                value = weight.toDouble(),
                level = if (weight >= 0.7f) "HIGH" else if (weight >= 0.4f) "MEDIUM" else "LOW"
            )
        }

        GuardianState.updateAssessmentSuccess(
            score = offlineResult.score.toDouble(),
            level = offlineResult.level,
            factors = offlineFactors,
            explanation = "${offlineResult.explanation} (Provisional offline assessment)",
            isProvisional = true,
            dataQuality = "Offline Fallback (Provisional)",
            timestamp = "PROVISIONAL_LOCAL"
        )

        // Verify provisional flag is set
        assertTrue("Offline evaluations must be marked provisional", GuardianState.isProvisional.value)
        assertTrue(GuardianState.assessmentExplanation.value.contains("Provisional"))
        assertEquals("Offline Fallback (Provisional)", GuardianState.dataQualityStatus.value)
        assertFalse(GuardianState.isAlerting.value)
    }

    @Test
    fun testUnavailableAndErrorStatesDoNotFabricateRisk() {
        // When location or connectivity fails completely
        GuardianState.setAssessmentUnavailable("Location data unavailable. Cannot assess risk.")

        assertTrue(GuardianState.assessmentState.value is AssessmentUiState.Unavailable)
        val unavailableState = GuardianState.assessmentState.value as AssessmentUiState.Unavailable
        assertEquals("Location data unavailable. Cannot assess risk.", unavailableState.reason)

        // Test Error state
        GuardianState.setAssessmentError("Backend timeout 504")
        assertTrue(GuardianState.assessmentState.value is AssessmentUiState.Error)
        val errorState = GuardianState.assessmentState.value as AssessmentUiState.Error
        assertEquals("Backend timeout 504", errorState.message)

        assertFalse(GuardianState.isAlerting.value)
    }
}
