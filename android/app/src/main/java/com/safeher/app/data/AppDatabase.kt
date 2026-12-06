package com.safeher.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ContactEntity::class,
        QueuedLocationEntity::class,
        QueuedSosEntity::class,
        LocalRiskZone::class,
        LocalRiskAssessment::class,
        LocalJourney::class,
        LocalJourneyLocation::class,
        LocalJourneyRiskEvent::class,
        LocalEmergencyAlert::class,
        LocalBehaviorObservation::class,
        // Risk trend history & monitoring config (added v4)
        RiskHistoryEntry::class,
        MonitoringConfigCache::class
    ],
    version = 4,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun contactDao(): ContactDao
    abstract fun queuedLocationDao(): QueuedLocationDao
    abstract fun queuedSosDao(): QueuedSosDao

    abstract fun riskZoneDao(): RiskZoneDao
    abstract fun riskAssessmentDao(): RiskAssessmentDao
    abstract fun journeyDao(): JourneyDao
    abstract fun emergencyAlertDao(): EmergencyAlertDao
    abstract fun behaviorObservationDao(): BehaviorObservationDao

    // Risk trend history & monitoring config DAOs (v4)
    abstract fun riskHistoryDao(): RiskHistoryDao
    abstract fun monitoringConfigDao(): MonitoringConfigDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext, AppDatabase::class.java, "safeher.db"
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
    }
}
