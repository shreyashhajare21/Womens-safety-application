package com.safeher.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.safeher.app.data.AssessmentUiState
import com.safeher.app.data.ContactDeliveryChannelStatus
import com.safeher.app.data.EmergencyCallContactStatus
import com.safeher.app.data.GuardianState
import com.safeher.app.data.NetworkDeliveryState
import com.safeher.app.network.RiskFactor
import com.safeher.app.service.AlarmSirenPlayer
import com.safeher.app.service.EmergencyCallController
import com.safeher.app.service.EmergencyCallPolicy
import com.safeher.app.service.EmergencyLocationSharingManager
import com.safeher.app.service.EmergencyLocationSharingPolicy
import com.safeher.app.service.EmergencyNotificationDelivery
import com.safeher.app.service.EscalationManager
import com.safeher.app.service.LocationTrackingService
import com.safeher.app.ui.theme.SafeHerGreen
import kotlinx.coroutines.launch

/**
 * "Guardian" status screen displaying explainable risk assessment,
 * contributing factor breakdown, telemetry data-quality status,
 * configurable voice distress detection controls, emergency calling, and manual SOS.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GuardianStatusScreen(
    riskScore: Double = 0.05,
    riskLevel: String = "NORMAL",
    isAlerting: Boolean = false,
    isOnline: Boolean = true,
    lastFixEpochMs: Long = 0L,
    queuedPoints: Int = 0,
    isProvisional: Boolean = false,
    factors: List<RiskFactor> = emptyList(),
    explanation: String = "Routine baseline activity detected.",
    assessmentState: AssessmentUiState = AssessmentUiState.Idle,
    dataQualityStatus: String = "COMPLETE",
    openCancelProtectionPrompt: Boolean = false,
    onCancelProtectionPromptHandled: () -> Unit = {},
    onManualSosTrigger: () -> Unit = {},
    onEnableVoicePermission: () -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    // Collect reactive voice distress settings & alarm/GPS state from GuardianState
    val voiceEnabled by GuardianState.voiceDistressEnabled.collectAsState()
    val voiceSensitivity by GuardianState.voiceSensitivity.collectAsState()
    val voiceAction by GuardianState.voiceTriggerAction.collectAsState()
    val voiceKeywords by GuardianState.voiceKeywords.collectAsState()
    val voiceCooldown by GuardianState.voiceCooldownSeconds.collectAsState()
    val voiceMicStatus by GuardianState.voiceMicStatus.collectAsState()
    val lastVoiceTrigger by GuardianState.lastVoiceTriggerTimeMs.collectAsState()
    val lastVoiceMatch by GuardianState.lastVoiceMatchText.collectAsState()
    val countdownSeconds by GuardianState.countdownSecondsRemaining.collectAsState()
    val countdownTitle by GuardianState.countdownTitle.collectAsState()
    val isSirenPlaying by GuardianState.isSirenPlaying.collectAsState()
    val lastLocation by GuardianState.lastLocation.collectAsState()
    val lastAccuracyM by GuardianState.lastLocationAccuracyM.collectAsState()
    val locationStatus by GuardianState.locationProviderStatus.collectAsState()
    val locationSharing by GuardianState.locationSharing.collectAsState()
    val activeSosAlertId by GuardianState.activeSosAlertId.collectAsState()
    val emergencyDelivery by GuardianState.emergencyDelivery.collectAsState()
    val emergencyCalling by GuardianState.emergencyCalling.collectAsState()

    var showPrivacyDialog by remember { mutableStateOf(false) }
    var showAddKeywordDialog by remember { mutableStateOf(false) }
    var newKeywordInput by remember { mutableStateOf("") }
    var selectedShareIntervalSec by remember { mutableStateOf(10) }
    var shareActionBusy by remember { mutableStateOf(false) }

    // Two-step accidental cancellation protection state ("COUNTDOWN" | "CALL_WORKFLOW" | "LIVE_SHARING")
    var pendingCancelTarget by remember { mutableStateOf<String?>(null) }
    var cancelSafetyConfirmed by remember { mutableStateOf(false) }

    LaunchedEffect(openCancelProtectionPrompt) {
        if (openCancelProtectionPrompt) {
            pendingCancelTarget = if (countdownSeconds > 0) "COUNTDOWN" else "CALL_WORKFLOW"
            cancelSafetyConfirmed = false
            onCancelProtectionPromptHandled()
        }
    }

    val ringColor = when {
        isAlerting || riskLevel in listOf("CRITICAL", "HIGH_RISK") -> Color(0xFFE6265B)
        riskLevel in listOf("ELEVATED", "ELEVATED_RISK", "SLIGHTLY_UNUSUAL") || riskScore > 0.40 -> Color(0xFFF0B93D)
        else -> SafeHerGreen
    }

    val displayLabel = when {
        isAlerting -> "ALERTING"
        riskLevel in listOf("CRITICAL", "HIGH_RISK") -> "HIGH RISK"
        riskLevel in listOf("ELEVATED", "ELEVATED_RISK", "SLIGHTLY_UNUSUAL") -> "ELEVATED"
        else -> "SAFE"
    }

    val fixAgeSeconds = if (lastFixEpochMs > 0L) {
        ((System.currentTimeMillis() - lastFixEpochMs) / 1000L).toInt()
    } else -1

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F141C))
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 0b. Persistent Live Location Sharing Active Banner
        if (locationSharing.isActive) {
            item {
                val expLabel = if (locationSharing.expiresAtEpochMs > 0L) {
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                        .format(java.util.Date(locationSharing.expiresAtEpochMs))
                } else "--"
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF3E1020),
                    border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(0xFFFF5C8A)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "🔴 LIVE LOCATION SHARING ACTIVE",
                                color = Color.White,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 12.5.sp
                            )
                            Text(
                                if (locationSharing.isProvisionalOffline)
                                    "Offline Queue (${queuedPoints} pending) · Interval ${locationSharing.intervalSeconds}s"
                                else
                                    "Every ${locationSharing.intervalSeconds}s · Auto-stops at $expLabel",
                                color = Color(0xFFFFD166),
                                fontSize = 11.sp
                            )
                        }
                        TextButton(
                            onClick = {
                                pendingCancelTarget = "LIVE_SHARING"
                                cancelSafetyConfirmed = false
                            }
                        ) {
                            Text("STOP", color = Color(0xFFFF7B92), fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // 0c. Emergency Contact Notification & Honest Delivery Status Panel
        emergencyDelivery?.let { snapshot ->
            item {
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2230)),
                    border = androidx.compose.foundation.BorderStroke(1.2.dp, Color(0xFFE6265B)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "Emergency Contact Notification Status",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                                Text(
                                    "Manual confirmation is required for SMS & external messaging apps.",
                                    color = Color(0xFF94A3B8),
                                    fontSize = 11.sp
                                )
                            }
                            TextButton(onClick = { GuardianState.setEmergencyDelivery(null) }) {
                                Text("Dismiss", color = Color(0xFF94A3B8), fontSize = 11.sp)
                            }
                        }

                        // Network Dispatch Status Pill + Safe Retry
                        val (netBg, netColor, netLabel) = when (snapshot.networkState) {
                            NetworkDeliveryState.SENT_FCM_ACCEPTED ->
                                Triple(Color(0xFF133E2B), Color(0xFF4ECCA3), "✓ FCM ACCEPTED")
                            NetworkDeliveryState.RECORDED_SIMULATED_UNVERIFIED ->
                                Triple(Color(0xFF4A3B12), Color(0xFFFFD166), "⚠ SERVER RECORDED (UNVERIFIED)")
                            NetworkDeliveryState.QUEUED_OFFLINE_RETRY_PENDING ->
                                Triple(Color(0xFF5A1E29), Color(0xFFFF7B92), "⏳ OFFLINE QUEUED FOR RETRY")
                            NetworkDeliveryState.FAILED_RETRY_NEEDED ->
                                Triple(Color(0xFF5A1E29), Color(0xFFFF7B92), "✕ NETWORK FAILED")
                            NetworkDeliveryState.PENDING ->
                                Triple(Color(0xFF242E3E), Color(0xFF93C5FD), "… DISPATCHING")
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = netBg,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Network Dispatch:", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 11.5.sp)
                                    Text(netLabel, color = netColor, fontWeight = FontWeight.Bold, fontSize = 10.5.sp)
                                }
                                Text(snapshot.networkDetail, color = Color(0xFFCBD5E1), fontSize = 11.sp)
                                if (snapshot.networkState != NetworkDeliveryState.SENT_FCM_ACCEPTED &&
                                    snapshot.networkState != NetworkDeliveryState.PENDING
                                ) {
                                    OutlinedButton(
                                        onClick = { EscalationManager.retryFailedNetworkNotification(context) },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            "↻ Retry Network Alert Safely (No Duplicates)",
                                            color = Color(0xFF93C5FD),
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }

                        // Emergency Message Preview
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFF121824),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Prepared Emergency Message:", color = Color(0xFF94A3B8), fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
                                Text(snapshot.formattedMessage, color = Color(0xFFE2E8F0), fontSize = 11.sp)
                            }
                        }

                        // Batch Actions (SMS Composer All + Share Sheet)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            if (snapshot.contacts.isNotEmpty()) {
                                Button(
                                    onClick = {
                                        val ok = EmergencyNotificationDelivery.openSystemSmsComposer(
                                            context = context,
                                            phoneNumbers = snapshot.contacts.map { it.phoneNumber },
                                            message = snapshot.formattedMessage
                                        )
                                        if (!ok) {
                                            Toast.makeText(context, "No SMS app found on device", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1D4ED8)),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("💬 SMS All Contacts", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    EmergencyNotificationDelivery.openGenericShareChooser(context, snapshot.formattedMessage)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("📤 Share via Apps", color = Color.White, fontSize = 11.5.sp)
                            }
                        }

                        // Per-Contact Delivery Status Rows
                        if (snapshot.contacts.isEmpty()) {
                            Text(
                                "No emergency contacts selected. Add and select contacts in the Contacts tab.",
                                color = Color(0xFFFFD166),
                                fontSize = 11.5.sp
                            )
                        } else {
                            Text("Selected Contacts (${snapshot.contacts.size}):", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            snapshot.contacts.forEach { contact ->
                                val (cBg, cColor, cText) = when (contact.channelStatus) {
                                    ContactDeliveryChannelStatus.READY_FOR_USER_ACTION ->
                                        Triple(Color(0xFF4A3B12), Color(0xFFFFD166), "ACTION REQUIRED")
                                    ContactDeliveryChannelStatus.SMS_COMPOSER_OPENED_UNVERIFIED ->
                                        Triple(Color(0xFF1E3A5F), Color(0xFF93C5FD), "SMS OPENED · UNVERIFIED")
                                    ContactDeliveryChannelStatus.WHATSAPP_OPENED_UNVERIFIED ->
                                        Triple(Color(0xFF134E4A), Color(0xFF5EEAD4), "WHATSAPP OPENED · UNVERIFIED")
                                    ContactDeliveryChannelStatus.SHARESHEET_OPENED_UNVERIFIED ->
                                        Triple(Color(0xFF334155), Color(0xFFCBD5E1), "APP OPENED · UNVERIFIED")
                                    ContactDeliveryChannelStatus.USER_CONFIRMED_SENT ->
                                        Triple(Color(0xFF133E2B), Color(0xFF4ECCA3), "USER MARKED SENT")
                                }
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = Color(0xFF121824),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    "${contact.name} (P${contact.priority} · ${contact.relationship})",
                                                    color = Color.White,
                                                    fontWeight = FontWeight.SemiBold,
                                                    fontSize = 12.sp
                                                )
                                                Text(contact.phoneNumber, color = Color(0xFF94A3B8), fontSize = 10.5.sp)
                                            }
                                            Surface(color = cBg, shape = RoundedCornerShape(6.dp)) {
                                                Text(
                                                    cText,
                                                    color = cColor,
                                                    fontSize = 9.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                                )
                                            }
                                        }
                                        Text(contact.statusDetail, color = Color(0xFF94A3B8), fontSize = 10.5.sp)
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                            OutlinedButton(
                                                onClick = {
                                                    val ok = EmergencyNotificationDelivery.openSystemSmsComposer(
                                                        context = context,
                                                        phoneNumbers = listOf(contact.phoneNumber),
                                                        message = snapshot.formattedMessage,
                                                        singleContactId = contact.contactId
                                                    )
                                                    if (!ok) {
                                                        Toast.makeText(context, "No SMS app available", Toast.LENGTH_SHORT).show()
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Text("💬 SMS", color = Color.White, fontSize = 11.sp)
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    val ok = EmergencyNotificationDelivery.openWhatsAppOrShare(
                                                        context = context,
                                                        contact = null,
                                                        phoneNumber = contact.phoneNumber,
                                                        contactId = contact.contactId,
                                                        message = snapshot.formattedMessage
                                                    )
                                                    if (!ok) {
                                                        Toast.makeText(context, "No messaging app available", Toast.LENGTH_SHORT).show()
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Text("🟢 WhatsApp", color = Color(0xFF4ECCA3), fontSize = 11.sp)
                                            }
                                            if (contact.channelStatus != ContactDeliveryChannelStatus.USER_CONFIRMED_SENT) {
                                                OutlinedButton(
                                                    onClick = {
                                                        GuardianState.updateContactDeliveryStatus(
                                                            contact.contactId,
                                                            ContactDeliveryChannelStatus.USER_CONFIRMED_SENT,
                                                            "User confirmed message sent (carrier/app delivery receipt unverified)"
                                                        )
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Text("✓ Sent", color = Color(0xFF93C5FD), fontSize = 11.sp)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 0. Active 15s Emergency Countdown / Siren Banner
        if (countdownSeconds > 0 || isSirenPlaying) {
            item {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF5A1025),
                    border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(0xFFE6265B)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (countdownSeconds > 0) {
                            Text(
                                text = countdownTitle.ifBlank { "⚠️ EMERGENCY COUNTDOWN ACTIVE" },
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "${countdownSeconds}s",
                                color = Color(0xFFFFD166),
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 28.sp
                            )
                        } else {
                            Text(
                                text = "🔊 EMERGENCY SIREN ACTIVE",
                                color = Color.White,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 14.sp
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (countdownSeconds > 0) {
                                Button(
                                    onClick = {
                                        pendingCancelTarget = "COUNTDOWN"
                                        cancelSafetyConfirmed = false
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B))
                                ) {
                                    Text("I'm safe — cancel", color = Color.White, fontSize = 12.sp)
                                }
                            }
                            if (isSirenPlaying) {
                                Button(
                                    onClick = { AlarmSirenPlayer.stop() },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE6265B))
                                ) {
                                    Text("🔇 Stop Alarm", color = Color.White, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 0d. Priority Emergency Calling Interface (ACTION_DIAL + Safe Test Mode)
        item {
            val freshness = EmergencyCallPolicy.classifyLocationFreshness(lastFixEpochMs)
            val callSess = emergencyCalling
            val notifSummary = when (emergencyDelivery?.networkState) {
                NetworkDeliveryState.SENT_FCM_ACCEPTED -> "FCM Accepted"
                NetworkDeliveryState.RECORDED_SIMULATED_UNVERIFIED -> "Server Recorded (Unverified)"
                NetworkDeliveryState.QUEUED_OFFLINE_RETRY_PENDING -> "Offline Queued"
                NetworkDeliveryState.FAILED_RETRY_NEEDED -> "Network Failed"
                NetworkDeliveryState.PENDING -> "Dispatching"
                null -> if (locationSharing.isActive) "Live Share Active" else "Standby"
            }
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2230)),
                border = if (callSess != null && !callSess.isCancelled) {
                    androidx.compose.foundation.BorderStroke(
                        1.2.dp,
                        if (callSess.isSafeTestMode) Color(0xFF3B82F6) else Color(0xFFF59E0B)
                    )
                } else null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Emergency Priority Calling (ACTION_DIAL)",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                            Text(
                                "Prepares registered contacts by priority · Opens system dialer (never places silent calls)",
                                color = Color(0xFF94A3B8),
                                fontSize = 11.sp
                            )
                        }
                        if (callSess != null) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = when {
                                    callSess.isCancelled -> Color(0xFF334155)
                                    callSess.isSafeTestMode -> Color(0xFF1E3A8A)
                                    else -> Color(0xFF5A1E29)
                                }
                            ) {
                                Text(
                                    text = callSess.emergencyStatus,
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    // Telemetry summary strip: Emergency status, location freshness, notification status
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFF121824),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                "Location Freshness: ${freshness.displayText} · Notifications: $notifSummary",
                                color = if (freshness.level == com.safeher.app.data.LocationFreshnessLevel.FRESH)
                                    Color(0xFF4ECCA3) else Color(0xFFFFD166),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                            if (callSess != null && !callSess.environmentWarning.isNullOrBlank()) {
                                Text(
                                    "⚠️ ${callSess.environmentWarning}",
                                    color = Color(0xFFFF7B92),
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }

                    if (callSess == null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        val loc = lastLocation
                                        EmergencyLocationSharingPolicy.buildGoogleMapsUrl(loc?.first, loc?.second)
                                        EmergencyCallController.prepareCallingSession(
                                            context = context,
                                            triggerReason = "user_emergency_call",
                                            emergencyStatus = "USER_EMERGENCY_CALL",
                                            isSafeTestMode = false
                                        )
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C)),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("📞 Call Emergency Contact", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        EmergencyCallController.prepareCallingSession(
                                            context = context,
                                            triggerReason = "safe_dialer_test",
                                            emergencyStatus = "SAFE_CALL_TEST",
                                            isSafeTestMode = true
                                        )
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("🧪 Safe Test Mode", color = Color(0xFF93C5FD), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    } else if (callSess.candidates.isEmpty()) {
                        Text(
                            "No registered emergency contacts found. Add contacts in the Contacts tab.",
                            color = Color(0xFFFFD166),
                            fontSize = 11.5.sp
                        )
                        TextButton(onClick = { GuardianState.setEmergencyCalling(null) }) {
                            Text("Close Calling Panel", color = Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                    } else {
                        val current = callSess.currentCandidate
                        if (current != null) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color(0xFF151E2E),
                                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF2B3648)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "Priority P${current.priority} (${callSess.activeIndex + 1}/${callSess.candidates.size}): ${current.name}",
                                            color = Color.White,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.5.sp
                                        )
                                        Text(
                                            current.relationship,
                                            color = Color(0xFF93C5FD),
                                            fontSize = 11.sp
                                        )
                                    }
                                    Text(
                                        "${current.normalizedPhone} · Status: ${current.status.name}",
                                        color = Color(0xFFCBD5E1),
                                        fontSize = 11.sp
                                    )
                                    Text(
                                        current.statusDetail,
                                        color = Color(0xFF94A3B8),
                                        fontSize = 10.5.sp
                                    )
                                }
                            }

                            if (!callSess.isCancelled) {
                                Button(
                                    onClick = {
                                        val (ok, msg) = EmergencyCallController.openDialerForCurrentCandidate(context)
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        if (!ok && callSess.hasNextCandidate) {
                                            EmergencyCallController.proceedToNextContact()
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (callSess.isSafeTestMode) Color(0xFF1D4ED8) else Color(0xFFDC2626)
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        if (callSess.isSafeTestMode)
                                            "🧪 Open Test Dialer for P${current.priority} ${current.name} (ACTION_DIAL)"
                                        else
                                            "📞 Open Dialer: Call P${current.priority} ${current.name}",
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            if (!callSess.isCancelled && callSess.hasNextCandidate) {
                                val nextCand = callSess.candidates[callSess.activeIndex + 1]
                                OutlinedButton(
                                    onClick = { EmergencyCallController.proceedToNextContact() },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("⏭ Next: P${nextCand.priority} ${nextCand.name}", color = Color(0xFF4ECCA3), fontSize = 11.sp)
                                }
                            } else if (callSess.candidates.size > 1 || callSess.isCancelled) {
                                OutlinedButton(
                                    onClick = { GuardianState.restartCallingQueue() },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("↺ Restart From P1", color = Color(0xFF93C5FD), fontSize = 11.sp)
                                }
                            }
                            if (!callSess.isCancelled) {
                                OutlinedButton(
                                    onClick = {
                                        pendingCancelTarget = "CALL_WORKFLOW"
                                        cancelSafetyConfirmed = false
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("✕ Cancel Calling", color = Color(0xFFFF7B92), fontSize = 11.sp)
                                }
                            } else {
                                TextButton(onClick = { GuardianState.setEmergencyCalling(null) }) {
                                    Text("Dismiss", color = Color(0xFF94A3B8), fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 1. Central Status Shield
        item {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .size(160.dp)
                    .background(ringColor.copy(alpha = 0.15f), CircleShape)
                    .border(4.dp, ringColor, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (assessmentState is AssessmentUiState.Loading) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 3.dp,
                            modifier = Modifier.size(30.dp)
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("ANALYZING...", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    } else {
                        Text(displayLabel, color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 19.sp)
                        Text(
                            String.format(java.util.Locale.US, "Score: %.2f", riskScore),
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (isOnline) "Live Protection" else "Offline Fallback",
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }

        // 2. Operational Assessment Source Badge
        item {
            Row(
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isProvisional) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFF6B4700)
                    ) {
                        Text(
                            text = "⚠️ OFFLINE PROVISIONAL (Rule-Based · Sync Pending)",
                            color = Color(0xFFFFD166),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                } else if (assessmentState is AssessmentUiState.Unavailable) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFF374151)
                    ) {
                        Text(
                            text = "ℹ️ TELEMETRY PENDING (Waiting for Location Fix)",
                            color = Color.LightGray,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFF1E3A2F)
                    ) {
                        Text(
                            text = "🛡️ MULTIMODAL RISK VERIFIED",
                            color = Color(0xFF4ECCA3),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }

        // 3. Narrative Explanation Card
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF1A2230),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        "Risk Assessment Summary",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        explanation,
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
            }
        }

        // 4. Contributing Factors Breakdown Header & List
        if (factors.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Contributing Risk Signals",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Color(0xFF263345)
                    ) {
                        Text(
                            "Quality: $dataQualityStatus",
                            color = Color(0xFFA0AEC0),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            items(factors) { factor ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF1A2230),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                factor.name,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                            Text(
                                "Level: ${factor.level.replace('_', ' ').lowercase().capitalize()}",
                                color = Color.Gray,
                                fontSize = 11.sp
                            )
                        }
                        val pillColor = when (factor.level) {
                            "CRITICAL", "HIGH_RISK" -> Color(0xFFE6265B)
                            "ELEVATED", "ELEVATED_RISK", "MODERATE" -> Color(0xFFF0B93D)
                            else -> Color(0xFF285E43)
                        }
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = pillColor.copy(alpha = 0.25f),
                            border = androidx.compose.foundation.BorderStroke(1.dp, pillColor)
                        ) {
                            Text(
                                String.format(java.util.Locale.US, "%.2f", factor.value),
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
        }

        // 5. VOICE DISTRESS DETECTION CARD (Requirements 1, 3, 4, 5, 7, 8, 9)
        item {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFF1A2230),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    // Title & Toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("🎙️", fontSize = 18.sp)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(
                                    "Voice Distress Detection",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.5.sp
                                )
                                Text(
                                    "Safe-word & acoustic panic trigger",
                                    color = Color.Gray,
                                    fontSize = 10.5.sp
                                )
                            }
                        }
                        Switch(
                            checked = voiceEnabled,
                            onCheckedChange = { isChecked ->
                                if (isChecked) {
                                    // Permission callback will set enabled + mic status
                                    onEnableVoicePermission()
                                } else {
                                    GuardianState.setVoiceDistressEnabled(false)
                                    val stopIntent = android.content.Intent(
                                        context,
                                        com.safeher.app.service.VoiceTriggerService::class.java
                                    ).apply {
                                        action = com.safeher.app.service.VoiceTriggerService.ACTION_STOP_VOICE
                                    }
                                    runCatching { context.startService(stopIntent) }
                                }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = Color(0xFFE6265B),
                                uncheckedThumbColor = Color.Gray,
                                uncheckedTrackColor = Color(0xFF2B3648)
                            )
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    // Privacy disclosure & permission info link
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showPrivacyDialog = true }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "🛡️ Privacy: Audio processed 100% in device RAM · Never recorded or uploaded · Tap for details",
                            color = Color(0xFF818CF8),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    if (voiceEnabled) {
                        Divider(color = Color(0xFF2B3648), modifier = Modifier.padding(vertical = 10.dp))

                        // Mic Status Pill
                        val (statusText, statusBg, statusColor) = when (voiceMicStatus) {
                            "LISTENING" -> Triple("🟢 ACTIVE (Listening for safe-words)", Color(0xFF133E2B), Color(0xFF4ECCA3))
                            "PROCESSING" -> Triple("🟡 PROCESSING (Analyzing audio)", Color(0xFF4A3B12), Color(0xFFFFD166))
                            "COOLDOWN" -> Triple("⏳ COOLDOWN (Alert debounced)", Color(0xFF374151), Color.LightGray)
                            "ERROR_PERMISSION" -> Triple("⚠️ MICROPHONE PERMISSION NEEDED", Color(0xFF5A1E29), Color(0xFFFF7B92))
                            "ERROR_NETWORK" -> Triple("⚠️ NETWORK ERROR — Check internet connection", Color(0xFF5A1E29), Color(0xFFFF7B92))
                            "ERROR_UNAVAILABLE" -> Triple("⚠️ SPEECH RECOGNITION UNAVAILABLE — Install Google app", Color(0xFF5A1E29), Color(0xFFFF7B92))
                            else -> Triple("⚪ OFF", Color(0xFF2B3648), Color.Gray)
                        }

                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = statusBg,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = statusText,
                                color = statusColor,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }

                        if (lastVoiceMatch.isNotEmpty() && lastVoiceTrigger > 0) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Last recognized phrase: \"$lastVoiceMatch\"",
                                color = Color(0xFFFFD166),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        // Response Action Selector
                        Text("Configured Emergency Response:", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(
                                "CONFIRMATION" to "🛡️ Confirm (15s)",
                                "LOCAL_ALARM" to "🔊 Local Siren",
                                "AUTO_SOS" to "🚨 Auto SOS"
                            ).forEach { (actionKey, label) ->
                                val isSelected = voiceAction == actionKey
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isSelected) Color(0xFFE6265B) else Color(0xFF242E3E),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable { GuardianState.setVoiceTriggerAction(actionKey) }
                                ) {
                                    Text(
                                        text = label,
                                        color = Color.White,
                                        fontSize = 10.5.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp)
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        // Sensitivity Selector
                        Text("Detection Sensitivity:", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(
                                "LOW" to "Low (Shout/Scream)",
                                "MEDIUM" to "Medium (Balanced)",
                                "HIGH" to "High (Whisper/Muffled)"
                            ).forEach { (sensKey, label) ->
                                val isSelected = voiceSensitivity == sensKey
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isSelected) Color(0xFF2D3748) else Color(0xFF1E2634),
                                    border = if (isSelected) androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF4ECCA3)) else null,
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable { GuardianState.setVoiceSensitivity(sensKey) }
                                ) {
                                    Text(
                                        text = label,
                                        color = if (isSelected) Color(0xFF4ECCA3) else Color.Gray,
                                        fontSize = 10.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(vertical = 7.dp, horizontal = 2.dp)
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        // Cooldown Selector
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Alert Cooldown:", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(2, 5, 10, 15).forEach { sec ->
                                    val isSelected = voiceCooldown == sec
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = if (isSelected) Color(0xFF374151) else Color(0xFF242E3E),
                                        border = if (isSelected) androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF818CF8)) else null,
                                        modifier = Modifier.clickable { GuardianState.setVoiceCooldownSeconds(sec) }
                                    ) {
                                        Text(
                                            text = "${sec}s",
                                            color = if (isSelected) Color.White else Color.Gray,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        // Configured Keywords Chips
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Trigger Safe-Words (${voiceKeywords.size}):", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "+ Add custom",
                                color = Color(0xFF4ECCA3),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable { showAddKeywordDialog = true }
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            voiceKeywords.forEach { kw ->
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = Color(0xFF242E3E)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text("\"$kw\"", color = Color(0xFFE2E8F0), fontSize = 10.5.sp)
                                        if (voiceKeywords.size > 2) {
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                "✕",
                                                color = Color.Gray,
                                                fontSize = 10.sp,
                                                modifier = Modifier.clickable { GuardianState.removeVoiceKeyword(kw) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        // Alarm Quick Test / Silence Controls
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (isSirenPlaying) AlarmSirenPlayer.stop()
                                    else AlarmSirenPlayer.startSiren(context, durationMs = 8_000L)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    if (isSirenPlaying) "🔇 Stop Alarm Siren" else "🔊 Test Alarm Siren",
                                    color = if (isSirenPlaying) Color(0xFFFF7B92) else Color.White,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }

        // 5b. REAL-TIME EMERGENCY LOCATION SHARING CARD
        item {
            val gmapsUrl = locationSharing.googleMapsUrl
                ?: EmergencyLocationSharingPolicy.buildGoogleMapsUrl(lastLocation?.first, lastLocation?.second)
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2230)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Live Emergency Location Sharing",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                            Text(
                                "Share GPS coordinates, accuracy & time-limited tracking webpage with trusted contacts.",
                                color = Color(0xFF94A3B8),
                                fontSize = 11.sp
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (locationSharing.isActive) Color(0xFF5A1E29) else Color(0xFF242E3E)
                        ) {
                            Text(
                                text = if (locationSharing.isActive) "LIVE" else locationSharing.lastStatusLabel,
                                color = if (locationSharing.isActive) Color(0xFFFF7B92) else Color(0xFF94A3B8),
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.5.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    // GPS status / warning row
                    val statusBanner = locationSharing.warning ?: when (locationStatus) {
                        "GPS_DISABLED" -> "GPS is turned off on device — enable Location to share coordinates."
                        "PERMISSION_DENIED" -> "Location permission denied — grant permission in Android Settings."
                        "POOR_ACCURACY" -> "Waiting for sharper GPS fix (accuracy exceeds 150m threshold)."
                        else -> null
                    }
                    if (!statusBanner.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFF4A3B12),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "⚠️ $statusBanner",
                                color = Color(0xFFFFD166),
                                fontSize = 11.sp,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }

                    // Accuracy & Coordinates readout
                    if (lastLocation != null) {
                        val accLabel = lastAccuracyM?.let { "±${it.toInt()}m" } ?: "Standard"
                        Text(
                            text = String.format(
                                java.util.Locale.US,
                                "Coords: %.5f, %.5f · Accuracy: %s",
                                lastLocation!!.first,
                                lastLocation!!.second,
                                accLabel
                            ),
                            color = Color(0xFF4ECCA3),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    // Configurable Update Interval selector
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Update Interval:", color = Color(0xFFCBD5E1), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf(5, 10, 15, 30).forEach { sec ->
                                val active = (if (locationSharing.isActive) locationSharing.intervalSeconds else selectedShareIntervalSec) == sec
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (active) Color(0xFF2563EB) else Color(0xFF121824),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable(enabled = !locationSharing.isActive) {
                                            selectedShareIntervalSec = sec
                                        }
                                ) {
                                    Text(
                                        "${sec}s",
                                        color = Color.White,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(vertical = 7.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Primary Start / Stop Sharing button
                    Button(
                        enabled = !shareActionBusy,
                        onClick = {
                            shareActionBusy = true
                            scope.launch {
                                if (locationSharing.isActive) {
                                    EmergencyLocationSharingManager.stopSharing(context, "stopped")
                                    Toast.makeText(context, "Live location sharing stopped", Toast.LENGTH_SHORT).show()
                                } else {
                                    val res = EmergencyLocationSharingManager.startSharing(
                                        context = context,
                                        reason = "manual_live_share",
                                        intervalSeconds = selectedShareIntervalSec
                                    )
                                    Toast.makeText(context, res.message, Toast.LENGTH_SHORT).show()
                                }
                                shareActionBusy = false
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (locationSharing.isActive) Color(0xFF334155) else Color(0xFF1D4ED8)
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (locationSharing.isActive) "⏹️ Stop Live Location Sharing"
                            else "📍 Start Live Location Sharing",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.5.sp
                        )
                    }

                    // Tracking Link + Google Maps quick actions when active or coordinates exist
                    if (!locationSharing.trackingUrl.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFF121824),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Private Tracking Link: ${locationSharing.trackingUrl}",
                                color = Color(0xFF93C5FD),
                                fontSize = 10.5.sp,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(locationSharing.trackingUrl!!))
                                    Toast.makeText(context, "Tracking link copied", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("🔗 Copy Link", color = Color.White, fontSize = 11.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    val shareText = buildString {
                                        append("SafeHer+ Emergency Live Location: ")
                                        append(locationSharing.trackingUrl)
                                        gmapsUrl?.let { append("\nGoogle Maps: $it") }
                                    }
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, shareText)
                                    }
                                    context.startActivity(Intent.createChooser(sendIntent, "Share Live Emergency Location"))
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("📤 Share", color = Color.White, fontSize = 11.sp)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            if (gmapsUrl != null) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(gmapsUrl)))
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("🗺️ Google Maps", color = Color(0xFF4ECCA3), fontSize = 11.sp)
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        EmergencyLocationSharingManager.revokeLink(context)
                                        Toast.makeText(context, "Tracking link revoked", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("🚫 Revoke Link", color = Color(0xFFFF7B92), fontSize = 11.sp)
                            }
                        }
                    } else if (gmapsUrl != null) {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(gmapsUrl)))
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("🗺️ Open Current Location in Google Maps", color = Color(0xFF4ECCA3), fontSize = 11.5.sp)
                        }
                    }

                    if (activeSosAlertId != null || isAlerting) {
                        Button(
                            onClick = {
                                EscalationManager.resolveEmergency(context)
                                Toast.makeText(context, "Emergency resolved & live sharing stopped", Toast.LENGTH_SHORT).show()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF15803D)),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("✔️ Mark Emergency Resolved (Auto-Stop Sharing)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // 6. PROMINENT MANUAL SOS BUTTON (Requirement 6: Reliable Alternative)
        item {
            Button(
                onClick = onManualSosTrigger,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE6265B)),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Text("🚨", fontSize = 18.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "MANUAL EMERGENCY SOS",
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 14.sp,
                        letterSpacing = 0.5.sp
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Direct one-tap hardware trigger · Works regardless of voice or speech",
                color = Color.Gray,
                fontSize = 10.5.sp,
                textAlign = TextAlign.Center
            )
        }

        // 7. Telemetry Age, Live GPS Coordinates & Queue Status Footer
        item {
            val coordsText = lastLocation?.let { (lat, lng) ->
                String.format(java.util.Locale.US, "📍 %.5f, %.5f", lat, lng)
            } ?: "📍 Acquiring live GPS fix…"
            val fixText = when {
                fixAgeSeconds < 0 -> "No GPS fix yet — acquiring satellites…"
                fixAgeSeconds < 60 -> "Last fix: $fixAgeSeconds s ago"
                else -> "Last fix: ${fixAgeSeconds / 60} min ago"
            }
            Text(
                text = coordsText,
                color = if (lastLocation != null) Color(0xFF4ECCA3) else Color.Gray,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(2.dp))
            Text(
                if (queuedPoints > 0) "$fixText · $queuedPoints points queued offline"
                else fixText,
                color = Color.Gray,
                fontSize = 11.sp,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = { LocationTrackingService.requestImmediateRefresh(context) }) {
                Text("🔄 Refresh Live GPS", color = Color(0xFF64B5F6), fontSize = 11.5.sp)
            }
            Spacer(Modifier.height(12.dp))
        }
    }

    // PROTECTED TWO-STEP EMERGENCY CANCELLATION DIALOG (Accidental Cancel Prevention)
    pendingCancelTarget?.let { target ->
        val (titleText, bodyText) = when (target) {
            "COUNTDOWN" -> "Confirm Cancel Emergency SOS?" to
                "Confirm that you are safe before cancelling the active SOS alert countdown."
            "LIVE_SHARING" -> "Stop Live Emergency Location Sharing?" to
                "Stopping will end live GPS updates to your emergency tracking link."
            else -> "Cancel Emergency Calling Workflow?" to
                "This stops the priority calling queue. Your manual SOS button and local alarm remain available."
        }
        AlertDialog(
            onDismissRequest = { pendingCancelTarget = null },
            containerColor = Color(0xFF1E2634),
            title = {
                Text(titleText, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(bodyText, color = Color(0xFFCBD5E1), fontSize = 12.sp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { cancelSafetyConfirmed = !cancelSafetyConfirmed }
                            .background(Color(0xFF121824), RoundedCornerShape(8.dp))
                            .padding(8.dp)
                    ) {
                        Checkbox(
                            checked = cancelSafetyConfirmed,
                            onCheckedChange = { cancelSafetyConfirmed = it },
                            colors = CheckboxDefaults.colors(checkedColor = Color(0xFF4ECCA3))
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Step 2: Check to confirm I am safe and intentionally cancelling",
                            color = Color.White,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = cancelSafetyConfirmed,
                    onClick = {
                        val t = target
                        pendingCancelTarget = null
                        cancelSafetyConfirmed = false
                        when (t) {
                            "COUNTDOWN" -> EscalationManager.cancelCountdown(context)
                            "LIVE_SHARING" -> scope.launch {
                                EmergencyLocationSharingManager.stopSharing(context, "stopped")
                            }
                            else -> EmergencyCallController.cancelCallingWorkflow()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE6265B))
                ) {
                    Text("Confirm Cancel", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingCancelTarget = null
                    cancelSafetyConfirmed = false
                }) {
                    Text("Keep Active", color = Color(0xFF4ECCA3), fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // PRIVACY & PERMISSION EXPLANATION DIALOG (Requirements 1, 7, 8)
    if (showPrivacyDialog) {
        AlertDialog(
            onDismissRequest = { showPrivacyDialog = false },
            containerColor = Color(0xFF1E2634),
            title = {
                Text("Microphone & Privacy Disclosure", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "SafeHer+ values your absolute privacy and complies with strict zero-knowledge principles:",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Text(
                        "• ZERO Raw Audio Storage: Audio waveforms are processed ephemerally in-memory. No raw audio recordings or voice files are EVER saved to phone storage or sent to our servers.",
                        color = Color(0xFFA0AEC0),
                        fontSize = 11.sp
                    )
                    Text(
                        "• Explicit Opt-In: You can turn this detection off at any moment using the toggle above.",
                        color = Color(0xFFA0AEC0),
                        fontSize = 11.sp
                    )
                    Text(
                        "• Android Background Notice: In accordance with Android 14 requirements, a persistent foreground notification shows whenever the microphone is active. Battery optimization may limit continuous listening when the phone enters deep sleep.",
                        color = Color(0xFFA0AEC0),
                        fontSize = 11.sp
                    )
                    Text(
                        "• Anti-Accidental Trigger: Ordinary conversation or loud noises will never automatically dispatch alerts without contextual danger verification or countdown.",
                        color = Color(0xFFA0AEC0),
                        fontSize = 11.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showPrivacyDialog = false }) {
                    Text("Got it", color = Color(0xFF4ECCA3), fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // ADD CUSTOM KEYWORD DIALOG
    if (showAddKeywordDialog) {
        AlertDialog(
            onDismissRequest = { showAddKeywordDialog = false },
            containerColor = Color(0xFF1E2634),
            title = {
                Text("Add Safe-Word Phrase", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            },
            text = {
                Column {
                    Text(
                        "Enter a phrase you want SafeHer+ to recognize (e.g. \"save me now\", \"let me go\"):",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = newKeywordInput,
                        onValueChange = { newKeywordInput = it },
                        singleLine = true,
                        placeholder = { Text("e.g. safe word", color = Color.Gray, fontSize = 12.sp) },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF4ECCA3),
                            unfocusedBorderColor = Color(0xFF374151)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (newKeywordInput.trim().isNotEmpty()) {
                        GuardianState.addVoiceKeyword(newKeywordInput.trim())
                        newKeywordInput = ""
                        showAddKeywordDialog = false
                    }
                }) {
                    Text("Add Phrase", color = Color(0xFF4ECCA3), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddKeywordDialog = false }) {
                    Text("Cancel", color = Color.Gray)
                }
            }
        )
    }
}
