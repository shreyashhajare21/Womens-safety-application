package com.safeher.app.ui.screens

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.safeher.app.data.AuthTokenStore
import com.safeher.app.network.RegisterRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import com.safeher.app.network.UserResponse
import com.safeher.app.ui.theme.SafeHerGreen
import kotlinx.coroutines.launch

/**
 * Screen providing user-facing Authentication, Profile management,
 * and Role-Based Authorization (RBAC) inspection.
 */
@Composable
fun AuthProfileScreen(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var currentUser by remember { mutableStateOf<UserResponse?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    var authTab by remember { mutableStateOf(0) } // 0 = Sign In, 1 = Register

    var emailInput by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var nameInput by remember { mutableStateOf("") }

    var errorMessage by remember { mutableStateOf<String?>(null) }
    var successMessage by remember { mutableStateOf<String?>(null) }

    // Load active profile on launch if token is present
    LaunchedEffect(Session.token) {
        if (!Session.token.isNullOrBlank()) {
            isLoading = true
            runCatching {
                RetrofitClient.api.getMe(Session.bearer)
            }.onSuccess { user ->
                currentUser = user
                AuthTokenStore.saveDisplayName(context, user.name)
                com.safeher.app.data.GuardianState.setUserDisplayName(user.name)
                errorMessage = null
            }.onFailure {
                // Token may be expired or invalid
                currentUser = null
            }
            isLoading = false
        } else {
            currentUser = null
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0F141C))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(Color(0xFF1E293B), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text("🔐", fontSize = 22.sp)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Security & Access Control",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = "Authentication, Roles & Authorization",
                        fontSize = 13.sp,
                        color = Color(0xFF94A3B8)
                    )
                }
            }
        }

        // Error and Success Feedback
        if (errorMessage != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF451A1A)),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = errorMessage ?: "",
                        color = Color(0xFFFF8B8B),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        if (successMessage != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF064E3B)),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = successMessage ?: "",
                        color = Color(0xFF6EE7B7),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        val user = currentUser
        if (user != null) {
            // =================================================================
            // 1. Authenticated User Profile & Authorization Details
            // =================================================================
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(52.dp)
                                    .background(SafeHerGreen.copy(alpha = 0.2f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = user.name.take(1).uppercase(),
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = SafeHerGreen
                                )
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = user.name,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                                Text(
                                    text = user.email,
                                    fontSize = 13.sp,
                                    color = Color(0xFF94A3B8)
                                )
                                Text(
                                    text = "User ID: #${user.id}",
                                    fontSize = 12.sp,
                                    color = Color(0xFF64748B)
                                )
                            }

                            // Role Badge (RBAC)
                            val isAdm = user.is_admin || user.role == "admin"
                            val badgeBg = if (isAdm) Color(0xFF581C87) else Color(0xFF065F46)
                            val badgeText = if (isAdm) "ADMIN" else "USER"
                            val badgeColor = if (isAdm) Color(0xFFD8B4FE) else Color(0xFF6EE7B7)

                            Surface(
                                color = badgeBg,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = badgeText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = badgeColor,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }

            // =================================================================
            // 2. Role-Based Access Control (RBAC) & Privileges
            // =================================================================
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Authorization & Privileges (RBAC)",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        val isAdm = user.is_admin || user.role == "admin"
                        PrivilegeRow("Emergency SOS Dispatch", true, "Allowed for all verified accounts")
                        PrivilegeRow("Continuous Risk Assessment", true, "Multi-modal ML scoring active")
                        PrivilegeRow("Personalization Profile", true, "Consented routine baseline enabled")
                        PrivilegeRow(
                            "Audit Logs & Admin Metrics",
                            isAdm,
                            if (isAdm) "Authorized (GET /admin/stats)" else "Restricted (Requires Admin Role)"
                        )
                        PrivilegeRow(
                            "Geo-Fence Risk Zone Creation",
                            isAdm,
                            if (isAdm) "Authorized (POST /riskzones)" else "Restricted (Admin Privileges Required)"
                        )
                    }
                }
            }

            // =================================================================
            // 3. Security, Token & Encryption Information
            // =================================================================
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Cryptography & Session State",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        SecurityDetailRow("Session Token", "Signed JWT Bearer")
                        SecurityDetailRow("Algorithm", "HS256 (HMAC-SHA256)")
                        SecurityDetailRow("Transport Security", "HTTPS / Strict Network Security Config")
                        SecurityDetailRow("Local Persistence", "Encrypted App DataStore")
                    }
                }
            }

            // =================================================================
            // 4. Runtime Permissions Status
            // =================================================================
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Device Permissions & Sensor Authorization",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        val fineLocation = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        val bt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                        } else true

                        PermissionRow("Fine GPS Location", fineLocation)
                        PermissionRow("Distress Audio / Mic", mic)
                        PermissionRow("System SMS Composer (No SEND_SMS)", true)
                        PermissionRow("Emergency Dialer (ACTION_DIAL · No CALL_PHONE)", true)
                        PermissionRow("Wearable / Bluetooth Link", bt)
                    }
                }
            }

            // Sign Out / Switch User Action
            item {
                Button(
                    onClick = {
                        coroutineScope.launch {
                            Session.token = ""
                            AuthTokenStore.save(context, "")
                            currentUser = null
                            successMessage = "Signed out successfully."
                            errorMessage = null
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Sign Out / Switch User", fontWeight = FontWeight.SemiBold, color = Color.White)
                }
            }

        } else {
            // =================================================================
            // 5. Unauthenticated Mode: Sign In / Create Account Tabs
            // =================================================================
            item {
                TabRow(
                    selectedTabIndex = authTab,
                    containerColor = Color(0xFF1E293B),
                    contentColor = Color.White
                ) {
                    Tab(
                        selected = authTab == 0,
                        onClick = { authTab = 0; errorMessage = null; successMessage = null },
                        text = { Text("Sign In", fontWeight = FontWeight.SemiBold) }
                    )
                    Tab(
                        selected = authTab == 1,
                        onClick = { authTab = 1; errorMessage = null; successMessage = null },
                        text = { Text("Create Account", fontWeight = FontWeight.SemiBold) }
                    )
                }
            }

            if (authTab == 0) {
                // SIGN IN FORM
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "Sign In to SafeHer+",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Spacer(modifier = Modifier.height(12.dp))

                            OutlinedTextField(
                                value = emailInput,
                                onValueChange = { emailInput = it },
                                label = { Text("Email Address") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            OutlinedTextField(
                                value = passwordInput,
                                onValueChange = { passwordInput = it },
                                label = { Text("Password") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(16.dp))

                            Button(
                                onClick = {
                                    if (emailInput.isBlank() || passwordInput.isBlank()) {
                                        errorMessage = "Please enter both email and password."
                                        return@Button
                                    }
                                    isLoading = true
                                    errorMessage = null
                                    coroutineScope.launch {
                                        runCatching {
                                            val resp = RetrofitClient.api.login(emailInput.trim(), passwordInput)
                                            Session.token = resp.access_token
                                            AuthTokenStore.save(context, resp.access_token)
                                            RetrofitClient.api.getMe(Session.bearer)
                                        }.onSuccess { user ->
                                            currentUser = user
                                            AuthTokenStore.saveDisplayName(context, user.name)
                                            com.safeher.app.data.GuardianState.setUserDisplayName(user.name)
                                            successMessage = "Signed in as ${user.name}."
                                            emailInput = ""
                                            passwordInput = ""
                                        }.onFailure { err ->
                                            errorMessage = "Sign in failed: ${err.message ?: "Invalid email or password."}"
                                        }
                                        isLoading = false
                                    }
                                },
                                enabled = !isLoading,
                                colors = ButtonDefaults.buttonColors(containerColor = SafeHerGreen),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (isLoading) {
                                    CircularProgressIndicator(color = Color.White, modifier = Modifier.size(20.dp))
                                } else {
                                    Text("Sign In", fontWeight = FontWeight.Bold, color = Color.White)
                                }
                            }
                        }
                    }
                }
            } else {
                // REGISTER FORM
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "Create Protected Account",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Spacer(modifier = Modifier.height(12.dp))

                            OutlinedTextField(
                                value = nameInput,
                                onValueChange = { nameInput = it },
                                label = { Text("Full Name") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            OutlinedTextField(
                                value = emailInput,
                                onValueChange = { emailInput = it },
                                label = { Text("Email Address") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            OutlinedTextField(
                                value = passwordInput,
                                onValueChange = { passwordInput = it },
                                label = { Text("Password (min 8 characters)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(16.dp))

                            Button(
                                onClick = {
                                    if (nameInput.isBlank() || emailInput.isBlank() || passwordInput.isBlank()) {
                                        errorMessage = "All fields are required."
                                        return@Button
                                    }
                                    if (passwordInput.length < 8) {
                                        errorMessage = "Password must be at least 8 characters long."
                                        return@Button
                                    }
                                    isLoading = true
                                    errorMessage = null
                                    coroutineScope.launch {
                                        runCatching {
                                            val resp = RetrofitClient.api.register(
                                                RegisterRequest(nameInput.trim(), emailInput.trim(), passwordInput)
                                            )
                                            Session.token = resp.access_token
                                            AuthTokenStore.save(context, resp.access_token)
                                            RetrofitClient.api.getMe(Session.bearer)
                                        }.onSuccess { user ->
                                            currentUser = user
                                            AuthTokenStore.saveDisplayName(context, user.name)
                                            com.safeher.app.data.GuardianState.setUserDisplayName(user.name)
                                            successMessage = "Account created and authenticated."
                                            nameInput = ""
                                            emailInput = ""
                                            passwordInput = ""
                                        }.onFailure { err ->
                                            errorMessage = "Registration failed: ${err.message ?: "Email may already be registered."}"
                                        }
                                        isLoading = false
                                    }
                                },
                                enabled = !isLoading,
                                colors = ButtonDefaults.buttonColors(containerColor = SafeHerGreen),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (isLoading) {
                                    CircularProgressIndicator(color = Color.White, modifier = Modifier.size(20.dp))
                                } else {
                                    Text("Register & Activate Protection", fontWeight = FontWeight.Bold, color = Color.White)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PrivilegeRow(name: String, granted: Boolean, note: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Text(
            text = if (granted) "✓" else "✕",
            color = if (granted) Color(0xFF10B981) else Color(0xFFEF4444),
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = name, fontSize = 13.sp, color = Color.White, fontWeight = FontWeight.Medium)
            Text(text = note, fontSize = 11.sp, color = Color(0xFF94A3B8))
        }
    }
}

@Composable
private fun PermissionRow(name: String, granted: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Text(text = name, fontSize = 13.sp, color = Color(0xFFCBD5E1))
        Surface(
            color = if (granted) Color(0xFF064E3B) else Color(0xFF451A1A),
            shape = RoundedCornerShape(4.dp)
        ) {
            Text(
                text = if (granted) "GRANTED" else "DENIED",
                color = if (granted) Color(0xFF6EE7B7) else Color(0xFFFF8B8B),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun SecurityDetailRow(label: String, value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {
        Text(text = label, fontSize = 12.sp, color = Color(0xFF94A3B8))
        Text(text = value, fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Medium)
    }
}

