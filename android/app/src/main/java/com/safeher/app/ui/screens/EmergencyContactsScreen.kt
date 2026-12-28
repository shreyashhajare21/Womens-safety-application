package com.safeher.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.safeher.app.data.*
import com.safeher.app.network.ContactTestResponse
import com.safeher.app.ui.theme.SafeHerGreen
import kotlinx.coroutines.launch

/**
 * Full Emergency Contacts Management screen supporting:
 * - Add / Edit / Delete / View ordered by priority
 * - Country code + phone validation & duplicate prevention
 * - Multi-contact selection for active SOS alerts
 * - Offline Room persistence & automatic server sync
 * - Non-alerting Dry-Run Configuration Test
 * - Emergency Calling, Location Sharing, and Consent/Privacy controls
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EmergencyContactsScreen(
    onRequestCallPermission: () -> Unit = {},
    onNavigateToGuardianTab: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { EmergencyContactsRepository(context) }

    val contacts by repo.observeContacts().collectAsState(initial = emptyList())
    val settings by repo.observeSettings().collectAsState(initial = LocalContactSettings())
    val isOnline by GuardianState.isOnline.collectAsState()
    val lastLocation by GuardianState.lastLocation.collectAsState()

    var showEditorDialog by remember { mutableStateOf(false) }
    var editingContact by remember { mutableStateOf<ContactEntity?>(null) }
    var deletingContact by remember { mutableStateOf<ContactEntity?>(null) }
    var dryRunResult by remember { mutableStateOf<ContactTestResponse?>(null) }
    var showPrivacyDialog by remember { mutableStateOf(false) }
    var bannerMessage by remember { mutableStateOf<String?>(null) }
    var isTesting by remember { mutableStateOf(false) }

    // Fetch latest remote contacts & settings on launch when online
    LaunchedEffect(Unit) {
        if (isOnline) {
            repo.refreshFromServer()
        }
    }

    val selectedCount = contacts.count { it.isSelected }
    val unsyncedCount = contacts.count { !it.isSynced }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F141C))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Header & Connectivity / Sync Summary
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .background(Color(0xFF1E293B), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("👥", fontSize = 20.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            "Emergency Contacts",
                            color = Color.White,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "$selectedCount of ${contacts.size} selected · Offline Ready",
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isOnline && unsyncedCount == 0) Color(0xFF133E2B) else Color(0xFF4A3B12)
                ) {
                    Text(
                        text = when {
                            !isOnline -> "OFFLINE CACHE"
                            unsyncedCount > 0 -> "$unsyncedCount PENDING SYNC"
                            else -> "SYNCED"
                        },
                        color = if (isOnline && unsyncedCount == 0) Color(0xFF4ECCA3) else Color(0xFFFFD166),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        if (!bannerMessage.isNullOrBlank()) {
            item {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFF1E293B),
                    border = BorderStroke(1.dp, Color(0xFF4ECCA3)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(bannerMessage!!, color = Color(0xFFE2E8F0), fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Text(
                            "✕",
                            color = Color.Gray,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .clickable { bannerMessage = null }
                                .padding(start = 8.dp)
                        )
                    }
                }
            }
        }

        // 2. Primary Action Bar (Add Contact + Select All / Clear)
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        editingContact = null
                        showEditorDialog = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE6265B)),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("+ Add Contact", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val selectTarget = selectedCount < contacts.size
                            repo.selectAll(selectTarget)
                        }
                    },
                    enabled = contacts.isNotEmpty(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        if (selectedCount < contacts.size) "Select All" else "Clear",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.sp
                    )
                }
            }
        }

        // 3. Contact Cards Ordered by Priority
        if (contacts.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2230)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("No trusted contacts added yet", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Add up to 10 prioritized contacts with country code so SafeHer+ can alert them via network or offline SMS during an SOS.",
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp
                        )
                    }
                }
            }
        } else {
            items(contacts, key = { it.id }) { contact ->
                ContactRowCard(
                    contact = contact,
                    onToggleSelect = { checked ->
                        scope.launch { repo.toggleSelection(contact, checked) }
                    },
                    onEdit = {
                        editingContact = contact
                        showEditorDialog = true
                    },
                    onDelete = {
                        deletingContact = contact
                    }
                )
            }
        }

        // 4. Dry-Run Configuration Test Card (No Real Alert Sent)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2230)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        "Verify Setup Without Alerting Anyone",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Runs a safe dry-run check of selected recipients, priority order, location link formatting, and call readiness. No real SMS or call is sent.",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.5.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            scope.launch {
                                isTesting = true
                                dryRunResult = repo.runDryRunTest(lastLocation?.first, lastLocation?.second)
                                isTesting = false
                            }
                        },
                        enabled = !isTesting,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (isTesting) "Running Dry-Run Check..." else "🧪 Test Contact Configuration (Dry Run)",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.5.sp
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val session = com.safeher.app.service.EmergencyCallController.prepareCallingSession(
                                    context = context,
                                    triggerReason = "safe_dialer_test",
                                    emergencyStatus = "SAFE_CALL_TEST",
                                    isSafeTestMode = true
                                )
                                bannerMessage = if (session.candidates.isEmpty()) {
                                    "Add at least one non-emergency contact to run a Safe Dialer Test."
                                } else {
                                    "Safe Dialer Test prepared for ${session.candidates.size} contact(s) in priority order — blocks 112/911."
                                }
                                if (session.candidates.isNotEmpty()) {
                                    onNavigateToGuardianTab()
                                }
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "📞 Safe Test: Emergency Dialer Queue (No 911/112)",
                            color = Color(0xFF93C5FD),
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }

        // 5. Emergency Calling & Location Sharing Settings
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2230)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Emergency Calling & Location Sharing",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )

                    SettingSwitchRow(
                        title = "Emergency Dialer Integration (ACTION_DIAL)",
                        subtitle = "Prepares prioritized contact queue & opens device dialer on SOS (zero CALL_PHONE permission; never dials silently)",
                        checked = settings.emergencyCallingEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                repo.saveSettings(settings.copy(emergencyCallingEnabled = enabled))
                            }
                        }
                    )

                    if (settings.emergencyCallingEnabled) {
                        SettingSwitchRow(
                            title = "Focus Priority 1 Contact Only",
                            subtitle = "Show only highest-priority contact instead of P1 → P2 fallback queue",
                            checked = settings.callPriorityOnly,
                            onCheckedChange = { v ->
                                scope.launch { repo.saveSettings(settings.copy(callPriorityOnly = v)) }
                            }
                        )
                        SettingSwitchRow(
                            title = "Require Two-Step Cancel Confirmation",
                            subtitle = "Protects against accidental cancellation during SOS countdown or calling",
                            checked = settings.callConfirmationRequired,
                            onCheckedChange = { v ->
                                scope.launch { repo.saveSettings(settings.copy(callConfirmationRequired = v)) }
                            }
                        )
                    }

                    HorizontalDivider(color = Color(0xFF2B3648))

                    SettingSwitchRow(
                        title = "Share Location with Contacts",
                        subtitle = "Includes live GPS coordinates & map link in SOS alerts",
                        checked = settings.locationSharingEnabled,
                        onCheckedChange = { v ->
                            scope.launch { repo.saveSettings(settings.copy(locationSharingEnabled = v)) }
                        }
                    )

                    if (settings.locationSharingEnabled) {
                        Text(
                            "Location Sharing Mode:",
                            color = Color(0xFFCBD5E1),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(
                                "EMERGENCY_ONLY" to "🚨 Emergencies Only",
                                "ACTIVE_JOURNEY" to "🗺️ Active Journeys",
                                "LIVE_CONTINUOUS" to "📍 Always Live"
                            ).forEach { (modeKey, label) ->
                                val active = settings.locationSharingMode == modeKey
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (active) Color(0xFF2D3748) else Color(0xFF242E3E),
                                    border = if (active) BorderStroke(1.dp, SafeHerGreen) else null,
                                    modifier = Modifier.clickable {
                                        scope.launch {
                                            repo.saveSettings(settings.copy(locationSharingMode = modeKey))
                                        }
                                    }
                                ) {
                                    Text(
                                        text = label,
                                        color = if (active) SafeHerGreen else Color(0xFF94A3B8),
                                        fontSize = 11.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }

                        SettingSwitchRow(
                            title = "Include Map Link in SMS",
                            subtitle = "Appends OpenStreetMap link in offline cellular alerts",
                            checked = settings.includeLiveTrackingLink,
                            onCheckedChange = { v ->
                                scope.launch { repo.saveSettings(settings.copy(includeLiveTrackingLink = v)) }
                            }
                        )
                    }
                }
            }
        }

        // 6. Consent & Privacy Notice Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2230)),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(
                    1.dp,
                    if (settings.consentAccepted) Color(0xFF285E43) else Color(0xFF6B4700)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "🛡️ Consent & Privacy Controls",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        Text(
                            "Read Notice",
                            color = Color(0xFF818CF8),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clickable { showPrivacyDialog = true }
                        )
                    }

                    Text(
                        "Contacts are saved privately to your account and offline cache. Alerts and location links are transmitted only according to your active SOS and sharing preferences.",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                scope.launch {
                                    repo.saveSettings(settings.copy(consentAccepted = !settings.consentAccepted))
                                }
                            }
                    ) {
                        Checkbox(
                            checked = settings.consentAccepted,
                            onCheckedChange = { accepted ->
                                scope.launch {
                                    repo.saveSettings(settings.copy(consentAccepted = accepted))
                                }
                            },
                            colors = CheckboxDefaults.colors(checkedColor = SafeHerGreen)
                        )
                        Column {
                            Text(
                                "I consent to emergency contact alerts & location sharing",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                            if (settings.consentAccepted && !settings.consentTimestamp.isNullOrBlank()) {
                                Text(
                                    "Consent recorded (${settings.consentTimestamp})",
                                    color = Color(0xFF4ECCA3),
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
    }

    // Add / Edit Contact Dialog
    if (showEditorDialog) {
        ContactEditorDialog(
            initial = editingContact,
            existingContacts = contacts,
            onDismiss = { showEditorDialog = false },
            onSave = { name, cc, phone, rel, priority, selected ->
                scope.launch {
                    val result = if (editingContact == null) {
                        repo.addContact(name, cc, phone, rel, priority, selected)
                    } else {
                        repo.updateContact(editingContact!!, name, cc, phone, rel, priority, selected)
                    }
                    result.onSuccess {
                        showEditorDialog = false
                        bannerMessage = if (editingContact == null) "Saved \"${it.name}\" (Priority P${it.priority})" else "Updated \"${it.name}\""
                    }.onFailure { err ->
                        bannerMessage = err.message ?: "Failed to save contact"
                    }
                }
            }
        )
    }

    // Delete Confirmation Dialog
    deletingContact?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingContact = null },
            containerColor = Color(0xFF1E2634),
            title = { Text("Remove Emergency Contact?", color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Remove ${target.name} (${target.dialableNumber()}) from your emergency contacts?",
                    color = Color(0xFFCBD5E1),
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val toDelete = target
                    deletingContact = null
                    scope.launch {
                        repo.deleteContact(toDelete)
                        bannerMessage = "Removed ${toDelete.name}"
                    }
                }) {
                    Text("Delete", color = Color(0xFFFF7B92), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingContact = null }) {
                    Text("Cancel", color = Color.Gray)
                }
            }
        )
    }

    // Dry-Run Test Report Dialog
    dryRunResult?.let { report ->
        AlertDialog(
            onDismissRequest = { dryRunResult = null },
            containerColor = Color(0xFF1E2634),
            title = {
                Text(
                    "🧪 Dry-Run Configuration Test",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        color = Color(0xFF133E2B),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "SAFE DRY RUN: Real alert sent = ${report.real_alert_sent}. Zero SMS or calls dispatched.",
                            color = Color(0xFF4ECCA3),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(8.dp)
                        )
                    }

                    Text(
                        "Status: ${report.status} · Selected: ${report.selected_count}/${report.total_contacts}",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )

                    if (report.warnings.isNotEmpty()) {
                        report.warnings.forEach { w ->
                            Text("⚠️ $w", color = Color(0xFFFFD166), fontSize = 11.5.sp)
                        }
                    }

                    report.tested_contacts.forEach { item ->
                        Text(
                            "• P${item.priority} ${item.name} (${item.relationship}) · ${item.phone_normalized} · SMS=${if (item.would_receive_sms) "Ready" else "Off"} · Call=${if (item.would_receive_call) "Ready" else "Off"}",
                            color = Color(0xFFCBD5E1),
                            fontSize = 11.sp
                        )
                    }

                    HorizontalDivider(color = Color(0xFF2B3648))
                    Text("Simulated Alert Preview:", color = Color.Gray, fontSize = 10.5.sp)
                    Text(report.simulated_message_preview, color = Color(0xFFE2E8F0), fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { dryRunResult = null }) {
                    Text("Close", color = SafeHerGreen, fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // Full Privacy Notice Dialog
    if (showPrivacyDialog) {
        AlertDialog(
            onDismissRequest = { showPrivacyDialog = false },
            containerColor = Color(0xFF1E2634),
            title = { Text("Emergency Contacts Privacy Policy", color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Text(ContactValidator.PRIVACY_NOTICE, color = Color(0xFFCBD5E1), fontSize = 12.sp, lineHeight = 18.sp)
            },
            confirmButton = {
                TextButton(onClick = { showPrivacyDialog = false }) {
                    Text("Got it", color = SafeHerGreen, fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}

@Composable
private fun ContactRowCard(
    contact: ContactEntity,
    onToggleSelect: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2230)),
        shape = RoundedCornerShape(12.dp),
        border = if (contact.isSelected) BorderStroke(1.dp, Color(0xFF285E43)) else null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = contact.isSelected,
                onCheckedChange = onToggleSelect,
                colors = CheckboxDefaults.colors(checkedColor = SafeHerGreen)
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(
                        color = if (contact.priority == 1) Color(0xFFE6265B) else Color(0xFF2D3748),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            "P${contact.priority}",
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(contact.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Surface(
                        color = Color(0xFF242E3E),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            contact.relationship,
                            color = Color(0xFF93C5FD),
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    contact.dialableNumber(),
                    color = Color(0xFFCBD5E1),
                    fontSize = 12.5.sp
                )
                Text(
                    if (contact.isSynced) "✓ Synced & offline-cached" else "⏳ Saved offline — pending sync",
                    color = if (contact.isSynced) Color(0xFF4ECCA3) else Color(0xFFFFD166),
                    fontSize = 10.sp
                )
            }
            TextButton(onClick = onEdit, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text("Edit", color = Color(0xFF64B5F6), fontSize = 12.sp)
            }
            TextButton(onClick = onDelete, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text("Del", color = Color(0xFFFF7B92), fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = Color(0xFF94A3B8), fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = SafeHerGreen,
                uncheckedThumbColor = Color.Gray,
                uncheckedTrackColor = Color(0xFF2B3648)
            )
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContactEditorDialog(
    initial: ContactEntity?,
    existingContacts: List<ContactEntity>,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String, Int, Boolean) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var countryCode by remember { mutableStateOf(initial?.countryCode ?: "+91") }
    var phone by remember { mutableStateOf(initial?.phone ?: "") }
    var relationship by remember { mutableStateOf(initial?.relationship ?: "Family") }
    var priority by remember { mutableStateOf(initial?.priority ?: (existingContacts.size + 1).coerceAtMost(5)) }
    var isSelected by remember { mutableStateOf(initial?.isSelected ?: true) }
    var validationError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1E2634),
        title = {
            Text(
                if (initial == null) "Add Emergency Contact" else "Edit Emergency Contact",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; validationError = null },
                    label = { Text("Full Name") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedLabelColor = SafeHerGreen,
                        unfocusedLabelColor = Color.Gray
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                // Quick country code presets + editable code/phone row
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("+91", "+1", "+44", "+61", "+971").forEach { cc ->
                        val active = countryCode == cc
                        Surface(
                            color = if (active) Color(0xFF2D3748) else Color(0xFF151B26),
                            border = if (active) BorderStroke(1.dp, SafeHerGreen) else null,
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.clickable { countryCode = cc; validationError = null }
                        ) {
                            Text(cc, color = Color.White, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = countryCode,
                        onValueChange = { countryCode = it; validationError = null },
                        label = { Text("Code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedLabelColor = SafeHerGreen,
                            unfocusedLabelColor = Color.Gray
                        ),
                        modifier = Modifier.width(90.dp)
                    )
                    OutlinedTextField(
                        value = phone,
                        onValueChange = { phone = it; validationError = null },
                        label = { Text("Phone Number") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedLabelColor = SafeHerGreen,
                            unfocusedLabelColor = Color.Gray
                        ),
                        modifier = Modifier.weight(1f)
                    )
                }

                Text("Relationship:", color = Color(0xFFCBD5E1), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ContactValidator.SUPPORTED_RELATIONSHIPS.take(6).forEach { rel ->
                        val active = relationship == rel
                        Surface(
                            color = if (active) Color(0xFF2D3748) else Color(0xFF151B26),
                            border = if (active) BorderStroke(1.dp, Color(0xFF64B5F6)) else null,
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.clickable { relationship = rel }
                        ) {
                            Text(
                                rel,
                                color = if (active) Color(0xFF93C5FD) else Color.Gray,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    Text("Priority (1 = Primary):", color = Color(0xFFCBD5E1), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        (1..5).forEach { p ->
                            val active = priority == p
                            Surface(
                                color = if (active) Color(0xFFE6265B) else Color(0xFF151B26),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.clickable { priority = p }
                            ) {
                                Text(
                                    "P$p",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = { isSelected = it },
                        colors = CheckboxDefaults.colors(checkedColor = SafeHerGreen)
                    )
                    Text("Select for active SOS alerts", color = Color(0xFFE2E8F0), fontSize = 12.sp)
                }

                if (!validationError.isNullOrBlank()) {
                    Text(validationError!!, color = Color(0xFFFF7B92), fontSize = 11.5.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val valid = ContactValidator.validate(name, countryCode, phone, relationship, priority)
                valid.onFailure {
                    validationError = it.message
                }.onSuccess { parsed ->
                    if (ContactValidator.isDuplicate(existingContacts, parsed.normalizedE164, excludingLocalId = initial?.id)) {
                        validationError = "Duplicate contact: ${parsed.normalizedE164} already exists"
                    } else {
                        onSave(parsed.name, parsed.countryCode, parsed.localPhone, parsed.relationship, parsed.priority, isSelected)
                    }
                }
            }) {
                Text("Save", color = SafeHerGreen, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Color.Gray)
            }
        }
    )
}
