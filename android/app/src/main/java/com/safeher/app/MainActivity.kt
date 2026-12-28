package com.safeher.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.safeher.app.data.GuardianState
import com.safeher.app.journey.JourneyManager
import com.safeher.app.service.LocationTrackingService
import com.safeher.app.service.SensorMonitorService
import com.safeher.app.service.VoiceTriggerService
import com.safeher.app.ui.screens.AuthProfileScreen
import com.safeher.app.ui.screens.EmergencyContactsScreen
import com.safeher.app.ui.screens.GuardianStatusScreen
import com.safeher.app.ui.screens.SafetyMapScreen
import com.safeher.app.ui.theme.SafeHerPlusTheme

class MainActivity : ComponentActivity() {

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        startBackgroundGuards()
    }

    /** Dedicated launcher for RECORD_AUDIO – starts VoiceTriggerService on grant */
    private val requestAudioPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            GuardianState.setVoiceDistressEnabled(true)
            GuardianState.setVoiceMicStatus("LISTENING")
            try {
                startForegroundService(Intent(this, VoiceTriggerService::class.java))
            } catch (e: Exception) {
                e.printStackTrace()
                GuardianState.setVoiceMicStatus("ERROR_PERMISSION")
            }
        } else {
            GuardianState.setVoiceDistressEnabled(false)
            GuardianState.setVoiceMicStatus("ERROR_PERMISSION")
            Toast.makeText(
                this,
                "Microphone permission is required for Voice Distress Detection. Please grant it in Settings.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val requestCallPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private lateinit var journeyManager: JourneyManager
    private var requestCancelReviewSignal by mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("EXTRA_REQUEST_CANCEL_REVIEW", false)) {
            requestCancelReviewSignal = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        journeyManager = JourneyManager(this)
        ensurePermissionsThenStart()

        val eventType = intent?.getStringExtra("EXTRA_EVENT_TYPE")
        val defaultTab = if (eventType != null) 1 else 0
        val initialTab = intent?.getIntExtra("EXTRA_INITIAL_TAB", defaultTab) ?: defaultTab
        if (intent?.getBooleanExtra("EXTRA_REQUEST_CANCEL_REVIEW", false) == true) {
            requestCancelReviewSignal = true
        }

        setContent {
            SafeHerPlusTheme {
                var selectedTab by remember { mutableStateOf(initialTab) }

                Scaffold(
                    bottomBar = {
                        NavigationBar(
                            containerColor = Color(0xFF1A1F2C)
                        ) {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                label = { Text("Guardian", fontSize = 12.sp) },
                                icon = { Text("🛡️") },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedTextColor = Color.White,
                                    unselectedTextColor = Color.Gray,
                                    indicatorColor = Color(0xFF2D3748)
                                )
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                label = { Text("Map", fontSize = 11.sp) },
                                icon = { Text("🗺️") },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedTextColor = Color.White,
                                    unselectedTextColor = Color.Gray,
                                    indicatorColor = Color(0xFF2D3748)
                                )
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                label = { Text("Contacts", fontSize = 11.sp) },
                                icon = { Text("👥") },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedTextColor = Color.White,
                                    unselectedTextColor = Color.Gray,
                                    indicatorColor = Color(0xFF2D3748)
                                )
                            )
                            NavigationBarItem(
                                selected = selectedTab == 3,
                                onClick = { selectedTab = 3 },
                                label = { Text("Security", fontSize = 11.sp) },
                                icon = { Text("🔐") },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedTextColor = Color.White,
                                    unselectedTextColor = Color.Gray,
                                    indicatorColor = Color(0xFF2D3748)
                                )
                            )
                        }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        when (selectedTab) {
                            0 -> {
                                val risk by GuardianState.riskScore.collectAsState()
                                val riskLevel by GuardianState.riskLevel.collectAsState()
                                val alerting by GuardianState.isAlerting.collectAsState()
                                val online by GuardianState.isOnline.collectAsState()
                                val lastFixEpochMs by GuardianState.lastFixEpochMs.collectAsState()
                                val queued by GuardianState.queuedLocationPoints.collectAsState()
                                val isProvisional by GuardianState.isProvisional.collectAsState()
                                val factors by GuardianState.contributingFactors.collectAsState()
                                val explanation by GuardianState.assessmentExplanation.collectAsState()
                                val assessmentState by GuardianState.assessmentState.collectAsState()
                                val dataQuality by GuardianState.dataQualityStatus.collectAsState()
                                GuardianStatusScreen(
                                    riskScore = risk,
                                    riskLevel = riskLevel,
                                    isAlerting = alerting,
                                    isOnline = online,
                                    lastFixEpochMs = lastFixEpochMs,
                                    queuedPoints = queued,
                                    isProvisional = isProvisional,
                                    factors = factors,
                                    explanation = explanation,
                                    assessmentState = assessmentState,
                                    dataQualityStatus = dataQuality,
                                    openCancelProtectionPrompt = requestCancelReviewSignal,
                                    onCancelProtectionPromptHandled = { requestCancelReviewSignal = false },
                                    onManualSosTrigger = {
                                        val loc = GuardianState.lastLocation.value
                                        com.safeher.app.service.EscalationManager.raiseImmediate(
                                            this@MainActivity,
                                            riskScore = 1.0,
                                            reason = "manual_sos_button",
                                            lat = loc?.first,
                                            lng = loc?.second
                                        )
                                    },
                                    onEnableVoicePermission = {
                                        val hasAudio = ContextCompat.checkSelfPermission(
                                            this@MainActivity, Manifest.permission.RECORD_AUDIO
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (!hasAudio) {
                                            // Launch dedicated single-permission dialog
                                            requestAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
                                        } else {
                                            // Already granted – start service and update state
                                            GuardianState.setVoiceDistressEnabled(true)
                                            GuardianState.setVoiceMicStatus("LISTENING")
                                            try {
                                                startForegroundService(Intent(this@MainActivity, VoiceTriggerService::class.java))
                                            } catch (e: Exception) {
                                                e.printStackTrace()
                                                GuardianState.setVoiceMicStatus("ERROR_PERMISSION")
                                            }
                                        }
                                    }
                                )
                            }
                            1 -> {
                                SafetyMapScreen(journeyManager = journeyManager)
                            }
                            2 -> {
                                EmergencyContactsScreen(
                                    onNavigateToGuardianTab = { selectedTab = 0 }
                                )
                            }
                            3 -> {
                                AuthProfileScreen()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun ensurePermissionsThenStart() {
        startBackgroundGuards()
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions.launch(missing.toTypedArray())
        }
    }

    private fun startBackgroundGuards() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            try {
                startForegroundService(Intent(this, LocationTrackingService::class.java))
                startForegroundService(Intent(this, SensorMonitorService::class.java))
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (hasAudio && GuardianState.voiceDistressEnabled.value) {
            try {
                startForegroundService(Intent(this, VoiceTriggerService::class.java))
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }
}
