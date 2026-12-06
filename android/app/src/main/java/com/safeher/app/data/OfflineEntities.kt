package com.safeher.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

@Entity(tableName = "local_risk_zones")
data class LocalRiskZone(
    @PrimaryKey
    val id: Long,
    val lat: Double,
    val lng: Double,
    val radiusM: Double,
    val riskScore: Float,
    val label: String,
    val lastCachedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "local_risk_assessments")
data class LocalRiskAssessment(
    @PrimaryKey
    val clientId: String = UUID.randomUUID().toString(),
    val lat: Double,
    val lng: Double,
    val hour: Int,
    val riskScore: Float,
    val riskLevel: String,
    val factorsJson: String = "{}",
    val timestamp: Long = System.currentTimeMillis(),
    val syncStatus: SyncStatus = SyncStatus.PENDING
)

@Entity(tableName = "local_journeys")
data class LocalJourney(
    @PrimaryKey
    val clientId: String = UUID.randomUUID().toString(),
    val originLat: Double,
    val originLng: Double,
    val destLat: Double,
    val destLng: Double,
    val startedAt: Long = System.currentTimeMillis(),
    val status: String = "ACTIVE", // ACTIVE | COMPLETED | ALERTED | CANCELLED
    val lastLat: Double? = null,
    val lastLng: Double? = null,
    val lastPingAt: Long = System.currentTimeMillis(),
    val maxDeviationM: Double = 300.0,
    val syncStatus: SyncStatus = SyncStatus.PENDING
)

@Entity(
    tableName = "local_journey_locations",
    indices = [Index("journeyClientId"), Index("syncStatus")]
)
data class LocalJourneyLocation(
    @PrimaryKey
    val clientId: String = UUID.randomUUID().toString(),
    val journeyClientId: String,
    val lat: Double,
    val lng: Double,
    val speedMps: Float = 0.0f,
    val timestamp: Long = System.currentTimeMillis(),
    val syncStatus: SyncStatus = SyncStatus.PENDING
)

@Entity(
    tableName = "local_journey_risk_events",
    indices = [Index("journeyClientId"), Index("syncStatus")]
)
data class LocalJourneyRiskEvent(
    @PrimaryKey
    val clientId: String = UUID.randomUUID().toString(),
    val journeyClientId: String,
    val riskScore: Float,
    val riskLevel: String,
    val eventType: String, // ROUTE_DEVIATION | EXCESSIVE_STATIONARY | RISK_ZONE_ENTRY
    val lat: Double,
    val lng: Double,
    val timestamp: Long = System.currentTimeMillis(),
    val syncStatus: SyncStatus = SyncStatus.PENDING
)

@Entity(tableName = "local_emergency_alerts")
data class LocalEmergencyAlert(
    @PrimaryKey
    val clientId: String = UUID.randomUUID().toString(),
    val lat: Double?,
    val lng: Double?,
    val triggerType: String = "MANUAL_SOS", // MANUAL_SOS | IMPACT_DETECTED | ROUTE_DEVIATION | VOICE
    val riskScore: Float = 1.0f,
    val timestamp: Long = System.currentTimeMillis(),
    val syncStatus: SyncStatus = SyncStatus.PENDING,
    val deliveryNotice: String = "Saved locally — waiting for network"
)

@Entity(tableName = "local_behavior_observations")
data class LocalBehaviorObservation(
    @PrimaryKey
    val clientId: String = UUID.randomUUID().toString(),
    val lat: Double,
    val lng: Double,
    val hourOfDay: Int,
    val dayOfWeek: Int,
    val dwellMinutes: Double = 0.0,
    val isAnomaly: Boolean = false,
    val timestamp: Long = System.currentTimeMillis(),
    val syncStatus: SyncStatus = SyncStatus.PENDING
)
