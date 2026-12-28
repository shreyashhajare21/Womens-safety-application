package com.safeher.app.ui.screens

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.safeher.app.BuildConfig
import com.safeher.app.data.AppDatabase
import com.safeher.app.data.GuardianState
import com.safeher.app.data.LocalJourney
import com.safeher.app.data.LocalRiskZone
import com.safeher.app.journey.JourneyManager
import com.safeher.app.risk.OfflineRiskEvaluator
import com.safeher.app.service.EscalationManager
import com.safeher.app.ui.theme.SafeHerGreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.PolygonOptions
import org.maplibre.android.annotations.PolylineOptions
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

@Composable
fun SafetyMapScreen(
    journeyManager: JourneyManager? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val lastLocation by GuardianState.lastLocation.collectAsState()
    val riskScore by GuardianState.riskScore.collectAsState()
    val riskLevel by GuardianState.riskLevel.collectAsState()
    val isOnline by GuardianState.isOnline.collectAsState()
    val queuedPoints by GuardianState.queuedLocationPoints.collectAsState()
    val emergencyNotice by GuardianState.emergencyNotice.collectAsState()
    val activeJourney by GuardianState.activeJourney.collectAsState()
    val locationSharing by GuardianState.locationSharing.collectAsState()
    val lastAccuracyM by GuardianState.lastLocationAccuracyM.collectAsState()
    val emergencyDelivery by GuardianState.emergencyDelivery.collectAsState()
    val emergencyCalling by GuardianState.emergencyCalling.collectAsState()

    val db = remember { AppDatabase.getInstance(context) }
    val cachedRiskZones by db.riskZoneDao().observeAllZones().collectAsState(initial = emptyList())

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var hasCenteredCamera by remember { mutableStateOf(false) }
    var lastRenderedLoc by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var lastRenderedZoneCount by remember { mutableStateOf(-1) }
    val mapView = remember { MapView(context) }

    // Pre-seed default offline risk zones if Room cache is empty (so map works offline immediately)
    LaunchedEffect(Unit) {
        scope.launch(Dispatchers.IO) {
            if (db.riskZoneDao().getAllZones().isEmpty()) {
                db.riskZoneDao().insertZones(
                    listOf(
                        LocalRiskZone(
                            id = 1L,
                            lat = 18.6298,
                            lng = 73.8073,
                            radiusM = 400.0,
                            riskScore = 0.65f,
                            label = "Poorly lit stretch (reported)"
                        ),
                        LocalRiskZone(
                            id = 2L,
                            lat = 18.6450,
                            lng = 73.7900,
                            radiusM = 250.0,
                            riskScore = 0.35f,
                            label = "Isolated area after 10pm"
                        )
                    )
                )
            }
        }
    }

    // Manage MapView lifecycle in Compose
    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_CREATE -> mapView.onCreate(null)
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> mapView.onDestroy()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onDestroy()
        }
    }

    // Auto-center camera when the first location fix arrives
    LaunchedEffect(mapLibreMap, lastLocation) {
        val map = mapLibreMap ?: return@LaunchedEffect
        val (lat, lng) = lastLocation ?: return@LaunchedEffect
        if (!hasCenteredCamera) {
            hasCenteredCamera = true
            map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), 15.0))
        }
    }

    // Update map annotations when locations or risk zones change (with distance delta throttling)
    LaunchedEffect(mapLibreMap, lastLocation, cachedRiskZones, activeJourney) {
        val map = mapLibreMap ?: return@LaunchedEffect
        val loc = lastLocation

        // Avoid redraw only if location change < 10m AND risk zone list hasn't changed
        if (loc != null && lastRenderedLoc != null && lastRenderedZoneCount == cachedRiskZones.size) {
            val dist = OfflineRiskEvaluator.haversineM(
                loc.first, loc.second, lastRenderedLoc!!.first, lastRenderedLoc!!.second
            )
            if (dist < 10.0 && map.markers.isNotEmpty()) {
                return@LaunchedEffect
            }
        }
        lastRenderedLoc = loc
        lastRenderedZoneCount = cachedRiskZones.size
        map.clear()

        // 1. Plot cached risk zones as shaded circles + center pins (rendered purely offline via MapLibre)
        for (zone in cachedRiskZones) {
            val fillHex = when {
                zone.riskScore >= 0.7f -> "#44E6265B"
                zone.riskScore >= 0.4f -> "#44F0B93D"
                else -> "#442ECC71"
            }
            val strokeHex = when {
                zone.riskScore >= 0.7f -> "#E6265B"
                zone.riskScore >= 0.4f -> "#F0B93D"
                else -> "#2ECC71"
            }
            val circlePts = buildCirclePolygon(zone.lat, zone.lng, zone.radiusM)
            map.addPolygon(
                PolygonOptions()
                    .addAll(circlePts)
                    .fillColor(android.graphics.Color.parseColor(fillHex))
                    .strokeColor(android.graphics.Color.parseColor(strokeHex))
            )
            map.addMarker(
                MarkerOptions()
                    .position(LatLng(zone.lat, zone.lng))
                    .title("${zone.label} (${(zone.riskScore * 100).toInt()}% risk)")
                    .snippet("Radius: ${zone.radiusM.toInt()}m (Offline Cached)")
            )
        }

        // 2. Plot active journey path
        activeJourney?.let { journey ->
            val points = listOf(
                LatLng(journey.originLat, journey.originLng),
                LatLng(journey.lastLat ?: journey.originLat, journey.lastLng ?: journey.originLng),
                LatLng(journey.destLat, journey.destLng)
            )
            map.addPolyline(
                PolylineOptions()
                    .addAll(points)
                    .color(android.graphics.Color.parseColor("#4A90E2"))
                    .width(4f)
            )
        }

        // 3. User current position
        lastLocation?.let { (lat, lng) ->
            map.addMarker(
                MarkerOptions()
                    .position(LatLng(lat, lng))
                    .title("Your Current Location")
                    .snippet("Protected by SafeHer+")
            )
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Embedded MapLibre Native Map
        AndroidView(
            factory = {
                mapView.apply {
                    getMapAsync { map ->
                        mapLibreMap = map
                        val styleUrl = try {
                            BuildConfig.MAP_STYLE_URL
                        } catch (e: Exception) {
                            "https://basemaps.cartocdn.com/gl/voyager-gl-style/style.json"
                        }
                        map.setStyle(Style.Builder().fromUri(styleUrl)) {
                            val target = lastLocation?.let { LatLng(it.first, it.second) }
                                ?: LatLng(18.5204, 73.8567) // Default center (e.g. Pune)
                            map.cameraPosition = CameraPosition.Builder()
                                .target(target)
                                .zoom(14.0)
                                .build()
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Top HUD Overlay (Safety, Risk & Connectivity Status)
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = Color(0xEE1E2430)
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Risk Level Pill
                        val badgeColor = when {
                            riskScore >= 0.70 -> Color(0xFFE6265B)
                            riskScore >= 0.40 -> Color(0xFFF0B93D)
                            else -> SafeHerGreen
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = badgeColor,
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Text(
                                text = "RISK: $riskLevel (${(riskScore * 100).toInt()}%)",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }

                        // Network State Pill
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isOnline) Color(0xFF285E43) else Color(0xFF8B4513)
                        ) {
                            Text(
                                text = if (isOnline) "● ONLINE" else "⚡ OFFLINE MODE",
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Text(
                        text = emergencyNotice,
                        color = Color.LightGray,
                        fontSize = 12.sp
                    )

                    // Live GPS Location HUD Display
                    lastLocation?.let { (lat, lng) ->
                        Spacer(modifier = Modifier.height(6.dp))
                        val accSuffix = lastAccuracyM?.let { " (±${it.toInt()}m)" } ?: ""
                        Text(
                            text = "📍 Live Location: %.4f, %.4f%s".format(lat, lng, accSuffix),
                            color = Color(0xFF64B5F6),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    } ?: run {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "📍 Acquiring live GPS fix…",
                            color = Color(0xFFF0B93D),
                            fontSize = 12.sp
                        )
                    }

                    if (locationSharing.isActive) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFF5A1025),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "🔴 LIVE SHARING ACTIVE (${locationSharing.intervalSeconds}s interval)",
                                color = Color(0xFFFFD166),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                            )
                        }
                    }

                    emergencyDelivery?.let { delivery ->
                        if (delivery.contacts.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Button(
                                onClick = {
                                    com.safeher.app.service.EmergencyNotificationDelivery.openSystemSmsComposer(
                                        context = context,
                                        phoneNumbers = delivery.contacts.map { it.phoneNumber },
                                        message = delivery.formattedMessage
                                    )
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1D4ED8)),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "💬 Open SMS Composer (${delivery.contacts.size} contacts · Unverified)",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    emergencyCalling?.currentCandidate?.let { cand ->
                        if (!emergencyCalling!!.isCancelled) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Button(
                                onClick = {
                                    com.safeher.app.service.EmergencyCallController.openDialerForCurrentCandidate(context)
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C)),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "📞 Open Dialer: P${cand.priority} ${cand.name} (ACTION_DIAL)",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    if (queuedPoints > 0) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "$queuedPoints offline points stored locally (waiting for sync)",
                            color = Color(0xFFF0B93D),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    if (cachedRiskZones.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "${cachedRiskZones.size} risk zones cached for offline protection",
                            color = Color(0xFFA0AEC0),
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        // Bottom Controls: Re-center, Journey & Manual SOS
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Floating Actions: Mark Unsafe Zone + Re-Center
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        val target = lastLocation ?: (18.5204 to 73.8567)
                        scope.launch(Dispatchers.IO) {
                            val newZone = LocalRiskZone(
                                id = System.currentTimeMillis(),
                                lat = target.first,
                                lng = target.second,
                                radiusM = 350.0,
                                riskScore = 0.75f,
                                label = "Marked Unsafe Zone"
                            )
                            db.riskZoneDao().insertZones(listOf(newZone))
                            val allZones = db.riskZoneDao().getAllZones()
                            val eval = OfflineRiskEvaluator.evaluate(
                                lat = target.first,
                                lng = target.second,
                                cachedRiskZones = allZones
                            )
                            val factors = eval.factors.map { (k, v) ->
                                com.safeher.app.network.RiskFactor(
                                    name = k.replace('_', ' ').replaceFirstChar { it.uppercase() },
                                    value = v.toDouble(),
                                    level = OfflineRiskEvaluator.levelFromScore(v)
                                )
                            }
                            GuardianState.updateAssessmentSuccess(
                                score = eval.score.toDouble(),
                                level = eval.level,
                                factors = factors,
                                explanation = eval.explanation,
                                isProvisional = true,
                                dataQuality = "COMPLETE",
                                timestamp = java.text.SimpleDateFormat(
                                    "yyyy-MM-dd'T'HH:mm:ss'Z'",
                                    java.util.Locale.US
                                ).format(java.util.Date())
                            )
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2D3748)),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("⚠️ + Mark Unsafe Zone Here", color = Color(0xFFFFD166), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }

                FloatingActionButton(
                    onClick = {
                        lastLocation?.let { (lat, lng) ->
                            mapLibreMap?.animateCamera(
                                CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), 15.0)
                            )
                        }
                    },
                    containerColor = Color(0xFF2D3748),
                    contentColor = Color.White,
                    modifier = Modifier.size(48.dp)
                ) {
                    Text("📍", fontSize = 18.sp)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Manual SOS Emergency Action Button
            Button(
                onClick = {
                    val loc = lastLocation
                    EscalationManager.raiseCountdown(
                        context = context,
                        riskScore = 1.0,
                        reason = "MANUAL_SOS_BUTTON",
                        title = "EMERGENCY SOS INITIATED",
                        lat = loc?.first,
                        lng = loc?.second
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE6265B)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Text(
                    text = "TRIGGER EMERGENCY SOS",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
            }
        }
    }
}

private fun buildCirclePolygon(centerLat: Double, centerLng: Double, radiusM: Double, steps: Int = 32): List<LatLng> {
    val pts = ArrayList<LatLng>(steps + 1)
    val dLat = radiusM / 111320.0
    val cosLat = cos(Math.toRadians(centerLat)).coerceAtLeast(0.01)
    val dLng = radiusM / (111320.0 * cosLat)
    for (i in 0..steps) {
        val theta = 2.0 * Math.PI * i / steps
        pts.add(LatLng(centerLat + dLat * sin(theta), centerLng + dLng * cos(theta)))
    }
    return pts
}
