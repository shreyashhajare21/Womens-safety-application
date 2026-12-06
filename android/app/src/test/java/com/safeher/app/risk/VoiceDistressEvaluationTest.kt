package com.safeher.app.risk

import com.safeher.app.data.LocalRiskZone
import com.safeher.app.service.VoiceTriggerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests validating voice distress detection logic, contextual risk fusion,
 * benign conversational filtering, sensitivity thresholds, and cooldowns.
 */
class VoiceDistressEvaluationTest {

    @Test
    fun testBenignConversationalPhrasesAreRejected() {
        val benignPhrases = listOf(
            "I need to save money for travel",
            "Can you save this file for me",
            "How to save battery on Android",
            "Can you help me with my homework",
            "Thanks for the help yesterday",
            "I have an emergency fund at the bank"
        )

        for (phrase in benignPhrases) {
            val isBenign = VoiceTriggerService.isBenignCollision(phrase)
            assertTrue("Phrase '$phrase' must be flagged as benign non-emergency collision", isBenign)
        }
    }

    @Test
    fun testTrueDistressPhrasesAreNotFlaggedAsBenign() {
        val panicPhrases = listOf(
            "save me",
            "help me",
            "please save me now",
            "bachao bachao",
            "emergency sos",
            "koi madad karo"
        )

        for (phrase in panicPhrases) {
            val isBenign = VoiceTriggerService.isBenignCollision(phrase)
            assertFalse("Panic phrase '$phrase' must NOT be classified as benign", isBenign)
        }
    }

    @Test
    fun testOfflineRiskEvaluatorWithVoiceDistressInSafeContext() {
        // Broad daylight, familiar safe place, calm movement:
        // Voice keyword triggers high/elevated confirmation rather than instant critical SOS
        val res = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            speedMps = 1.0f,
            accelMag = 9.8f,
            stationarySeconds = 5.0f,
            hour = 14, // 2 PM
            isNearFrequentSafePlace = true,
            cachedRiskZones = emptyList(),
            voiceDistressDetected = true,
            voiceDistressConfidence = 0.85f,
            voicePhrase = "save me"
        )

        assertTrue(res.factors.containsKey("voice_distress"))
        assertEquals(0.85f, res.factors["voice_distress"])
        assertTrue("Safe daytime keyword should be capped at confirmation level (<0.90)", res.score < 0.90f)
        assertTrue(res.explanation.contains("confirmation recommended"))
    }

    @Test
    fun testOfflineRiskEvaluatorWithVoiceDistressInHazardousContext() {
        // Late night (2 AM), inside high risk zone, high distress phrase:
        val dangerZone = LocalRiskZone(
            id = 101L,
            lat = 18.5204,
            lng = 73.8567,
            radiusM = 400.0,
            riskScore = 0.85f,
            label = "Reported Dangerous Stretch"
        )

        val res = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            speedMps = 0.0f,
            accelMag = 9.8f,
            stationarySeconds = 40.0f,
            hour = 2, // 2 AM
            isNearFrequentSafePlace = false,
            cachedRiskZones = listOf(dangerZone),
            voiceDistressDetected = true,
            voiceDistressConfidence = 0.90f,
            voicePhrase = "bachao"
        )

        assertTrue("Voice distress in danger context must elevate to CRITICAL", res.score >= 0.88f)
        assertEquals("CRITICAL", res.level)
        assertTrue(res.shouldEscalate)
        assertTrue(res.explanation.contains("corroborated by environmental threat"))
    }

    @Test
    fun testOrdinarySpeechWithoutVoiceDistressProducesNormalBaseline() {
        val res = OfflineRiskEvaluator.evaluate(
            lat = 18.5204,
            lng = 73.8567,
            speedMps = 1.2f,
            accelMag = 9.8f,
            stationarySeconds = 10.0f,
            hour = 15,
            isNearFrequentSafePlace = true,
            voiceDistressDetected = false
        )

        assertEquals("NORMAL", res.level)
        assertFalse(res.shouldEscalate)
        assertFalse(res.factors.containsKey("voice_distress"))
    }
}
