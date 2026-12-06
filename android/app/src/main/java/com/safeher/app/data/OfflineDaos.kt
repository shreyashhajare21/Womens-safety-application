package com.safeher.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface RiskZoneDao {
    @Query("SELECT * FROM local_risk_zones")
    suspend fun getAllZones(): List<LocalRiskZone>

    @Query("SELECT * FROM local_risk_zones")
    fun observeAllZones(): Flow<List<LocalRiskZone>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertZones(zones: List<LocalRiskZone>)

    @Query("DELETE FROM local_risk_zones")
    suspend fun clearAll()
}

@Dao
interface RiskAssessmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(assessment: LocalRiskAssessment)

    @Query("SELECT * FROM local_risk_assessments WHERE syncStatus = :status ORDER BY timestamp ASC")
    suspend fun getBySyncStatus(status: SyncStatus): List<LocalRiskAssessment>

    @Query("UPDATE local_risk_assessments SET syncStatus = :status WHERE clientId IN (:clientIds)")
    suspend fun updateSyncStatus(clientIds: List<String>, status: SyncStatus)

    @Query("SELECT * FROM local_risk_assessments ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestAssessment(): LocalRiskAssessment?

    @Query("SELECT * FROM local_risk_assessments ORDER BY timestamp DESC LIMIT 1")
    fun observeLatestAssessment(): Flow<LocalRiskAssessment?>
}

@Dao
interface JourneyDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertJourney(journey: LocalJourney)

    @Update
    suspend fun updateJourney(journey: LocalJourney)

    @Query("SELECT * FROM local_journeys WHERE status = 'ACTIVE' LIMIT 1")
    suspend fun getActiveJourney(): LocalJourney?

    @Query("SELECT * FROM local_journeys WHERE status = 'ACTIVE' LIMIT 1")
    fun observeActiveJourney(): Flow<LocalJourney?>

    @Query("SELECT * FROM local_journeys WHERE clientId = :clientId")
    suspend fun getJourneyById(clientId: String): LocalJourney?

    @Query("SELECT * FROM local_journeys WHERE syncStatus = :status")
    suspend fun getJourneysBySyncStatus(status: SyncStatus): List<LocalJourney>

    @Query("UPDATE local_journeys SET syncStatus = :status WHERE clientId IN (:clientIds)")
    suspend fun updateJourneysSyncStatus(clientIds: List<String>, status: SyncStatus)

    // Journey Locations
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLocation(location: LocalJourneyLocation)

    @Query("SELECT * FROM local_journey_locations WHERE journeyClientId = :journeyClientId ORDER BY timestamp ASC")
    suspend fun getLocationsForJourney(journeyClientId: String): List<LocalJourneyLocation>

    @Query("SELECT * FROM local_journey_locations WHERE syncStatus = :status ORDER BY timestamp ASC")
    suspend fun getLocationsBySyncStatus(status: SyncStatus): List<LocalJourneyLocation>

    @Query("UPDATE local_journey_locations SET syncStatus = :status WHERE clientId IN (:clientIds)")
    suspend fun updateLocationsSyncStatus(clientIds: List<String>, status: SyncStatus)

    // Journey Risk Events
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRiskEvent(event: LocalJourneyRiskEvent)

    @Query("SELECT * FROM local_journey_risk_events WHERE syncStatus = :status ORDER BY timestamp ASC")
    suspend fun getRiskEventsBySyncStatus(status: SyncStatus): List<LocalJourneyRiskEvent>

    @Query("UPDATE local_journey_risk_events SET syncStatus = :status WHERE clientId IN (:clientIds)")
    suspend fun updateRiskEventsSyncStatus(clientIds: List<String>, status: SyncStatus)
}

@Dao
interface EmergencyAlertDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAlert(alert: LocalEmergencyAlert)

    @Update
    suspend fun updateAlert(alert: LocalEmergencyAlert)

    @Query("SELECT * FROM local_emergency_alerts WHERE syncStatus = :status ORDER BY timestamp ASC")
    suspend fun getAlertsBySyncStatus(status: SyncStatus): List<LocalEmergencyAlert>

    @Query("UPDATE local_emergency_alerts SET syncStatus = :status, deliveryNotice = :notice WHERE clientId IN (:clientIds)")
    suspend fun updateAlertsSyncStatus(clientIds: List<String>, status: SyncStatus, notice: String)

    @Query("SELECT * FROM local_emergency_alerts ORDER BY timestamp DESC LIMIT 1")
    fun observeLatestAlert(): Flow<LocalEmergencyAlert?>

    @Query("SELECT COUNT(*) FROM local_emergency_alerts WHERE syncStatus = 'PENDING'")
    fun observePendingCount(): Flow<Int>
}

@Dao
interface BehaviorObservationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertObservation(observation: LocalBehaviorObservation)

    @Query("SELECT * FROM local_behavior_observations WHERE syncStatus = :status ORDER BY timestamp ASC")
    suspend fun getObservationsBySyncStatus(status: SyncStatus): List<LocalBehaviorObservation>

    @Query("UPDATE local_behavior_observations SET syncStatus = :status WHERE clientId IN (:clientIds)")
    suspend fun updateObservationsSyncStatus(clientIds: List<String>, status: SyncStatus)

    @Query("SELECT * FROM local_behavior_observations WHERE hourOfDay = :hour ORDER BY timestamp DESC LIMIT 50")
    suspend fun getHistoricalAtHour(hour: Int): List<LocalBehaviorObservation>
}
