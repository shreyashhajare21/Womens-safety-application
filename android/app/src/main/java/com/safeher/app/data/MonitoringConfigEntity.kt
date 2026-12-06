package com.safeher.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Local cache of the monitoring configuration returned by `GET /monitoring/config`.
 *
 * A single row (keyed on [userId] = 0 for the currently authenticated user) is kept
 * and refreshed on every successful `GET /monitoring/config` call.  The [cachedAt]
 * field lets callers decide whether the cached value is stale enough to warrant a
 * network refresh.
 *
 * Polling intervals are stored in **seconds** to match the backend schema.
 */
@Entity(tableName = "monitoring_config")
data class MonitoringConfigCache(
    /** Always 0 — identifies the currently signed-in user's config row. */
    @PrimaryKey val userId: Int = 0,

    /** Active monitoring profile: BATTERY_SAVER | BALANCED | HIGH_VIGILANCE | CUSTOM */
    val profile: String,

    /** Journey state at the time the config was fetched: IDLE | ACTIVE | DEVIATED | … */
    val journeyState: String,

    /** Currently recommended polling interval (seconds) for the active journey state. */
    val currentPollingIntervalS: Int,

    /** Polling interval (seconds) when the user is idle (no active journey). */
    val idleIntervalS: Int,

    /** Polling interval (seconds) during an active journey. */
    val journeyIntervalS: Int,

    /** Polling interval (seconds) when a route deviation has been detected. */
    val deviatedIntervalS: Int,

    /** Polling interval (seconds) during night-time hours. */
    val nightIntervalS: Int,

    /** How many days of history the backend retains for this user's profile. */
    val retentionDays: Int,

    /**
     * JSON object describing per-sensor duty cycles, e.g.:
     * `{"accelerometer": 1.0, "gps": 0.5, "gyroscope": 0.3}`
     */
    val sensorDutyJson: String,

    /** Wall-clock epoch-ms when this row was written to the local cache. */
    val cachedAt: Long = System.currentTimeMillis()
)

/** Companion constants for cache freshness checks. */
object MonitoringConfigCachePolicy {
    /** Cached config is considered fresh for this many milliseconds (5 minutes). */
    const val FRESH_THRESHOLD_MS = 5 * 60 * 1_000L
}

// ---------------------------------------------------------------------------
// DAO
// ---------------------------------------------------------------------------

/**
 * DAO for [MonitoringConfigCache].
 *
 * The table always holds at most one row (userId = 0).  The REPLACE conflict
 * strategy means every successful network fetch overwrites the previous value.
 */
@Dao
interface MonitoringConfigDao {

    /**
     * Insert or update the cached monitoring config.
     * Called after every successful `GET /monitoring/config` response.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(config: MonitoringConfigCache)

    /** Return the cached config, or null if no config has been fetched yet. */
    @Query("SELECT * FROM monitoring_config WHERE userId = 0 LIMIT 1")
    suspend fun get(): MonitoringConfigCache?

    /**
     * Observe the cached config reactively.
     * Emits null until the first successful `GET /monitoring/config` response.
     */
    @Query("SELECT * FROM monitoring_config WHERE userId = 0 LIMIT 1")
    fun observe(): Flow<MonitoringConfigCache?>

    /** Remove the cached config (e.g. on logout or account switch). */
    @Query("DELETE FROM monitoring_config")
    suspend fun clear()
}
