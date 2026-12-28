package com.safeher.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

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
    version = 6,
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

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE contacts ADD COLUMN clientId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE contacts ADD COLUMN countryCode TEXT NOT NULL DEFAULT '+91'")
                db.execSQL("ALTER TABLE contacts ADD COLUMN normalizedPhone TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE contacts ADD COLUMN relationship TEXT NOT NULL DEFAULT 'Family'")
                db.execSQL("ALTER TABLE contacts ADD COLUMN priority INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE contacts ADD COLUMN isSelected INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE contacts ADD COLUMN pendingDelete INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE contacts ADD COLUMN updatedAtEpochMs INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE queued_locations ADD COLUMN accuracyM REAL")
                db.execSQL("ALTER TABLE queued_locations ADD COLUMN speedMps REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE queued_locations ADD COLUMN clientId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE queued_locations ADD COLUMN sharingSessionId TEXT")
            }
        }

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext, AppDatabase::class.java, "safeher.db"
                ).addMigrations(MIGRATION_4_5, MIGRATION_5_6)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
