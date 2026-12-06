package com.safeher.app.data

import android.util.Log
import com.safeher.app.network.ApiService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private const val TAG = "RiskTrendRepository"

/**
 * Repository that bridges the backend risk-history/trend/monitoring APIs with
 * the local Room cache.
 *
 * Design constraints:
 *  - Single source of truth: backend DB via `GET /risk/history`.
 *    The local Room tables are a cache, never the authority.
 *  - Offline-first: all methods fall back to Room when the network is unavailable.
 *  - Privacy: delete operations call the backend first; Room is updated to match.
 *  - Retention: after every bulk insert, [RISK_HISTORY_RETENTION_LIMIT] is enforced
 *    locally so Room never grows unboundedly.
 *
 * @param db            Application Room database.
 * @param api           Retrofit [ApiService] for backend calls.
 * @param tokenProvider Suspend function that returns the current JWT token, or null
 *                      when the user is not authenticated.  Typically a lambda that
 *                      calls [AuthTokenStore.load]:
 *                      ```kotlin
 *                      RiskTrendRepository(db, api) { AuthTokenStore.load(context) }
 *                      ```
 */
class RiskTrendRepository(
    private val db: AppDatabase,
    private val api: ApiService,
    private val tokenProvider: suspend () -> String?
) {

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    /** Returns "Bearer <token>" or throws if not authenticated. */
    private suspend fun bearer(): String {
        val tok = tokenProvider()
            ?: error("Not authenticated — no JWT token available")
        return "Bearer $tok"
    }

    /** Convert an ISO-8601 string (from backend) to epoch-milliseconds. */
    private fun isoToEpochMs(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            fmt.parse(iso.substringBefore(".") /* drop microseconds */)?.time ?: 0L
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse timestamp '$iso': ${e.message}")
            0L
        }
    }

    /** Map a network [RiskHistoryItemOut] to a Room [RiskHistoryEntry]. */
    private fun RiskHistoryItemOut.toEntity(): RiskHistoryEntry = RiskHistoryEntry(
        id                  = id,
        clientId            = clientId,
        timestamp           = isoToEpochMs(timestamp),
        riskScore           = riskScore,
        riskLevel           = riskLevel,
        riskCategory        = riskCategory,
        isConfirmedIncident = isConfirmedIncident,
        eventClassification = eventClassification,
        journeyId           = journeyId,
        journeyClientId     = journeyClientId,
        lat                 = lat,
        lng                 = lng,
        factorsJson         = factors.joinToString(",", "[", "]") { f ->
            """{"name":"${f.name}","value":${f.value},"level":"${f.level}"}"""
        },
        summaryExplanation  = summaryExplanation,
        safetyDisclaimer    = safetyDisclaimer,
        dataQualityJson     = dataQuality?.let {
            """{"status":"${it.status}","confidence_score":${it.confidenceScore}}"""
        },
        syncedAt            = System.currentTimeMillis()
    )

    // ---------------------------------------------------------------------------
    // Risk History — fetch & cache
    // ---------------------------------------------------------------------------

    /**
     * Fetch a page of risk history from the backend and cache it locally.
     *
     * On success the page's items are upserted into Room and the local retention
     * limit is enforced.  On network failure the error is returned as [Result.failure]
     * and callers should fall back to [getLocalHistory].
     *
     * @param page             1-based page number.
     * @param limit            Items per page (backend max = 100).
     * @param isConfirmedIncident  `true` = only confirmed incidents; `false` = only
     *                             estimates; `null` = all.
     */
    suspend fun fetchAndCacheHistory(
        page: Int = 1,
        limit: Int = 20,
        isConfirmedIncident: Boolean? = null,
        journeyId: Int? = null,
        journeyClientId: String? = null,
        startTime: String? = null,
        endTime: String? = null
    ): Result<RiskHistoryPaginatedOut> = withContext(Dispatchers.IO) {
        runCatching {
            val response = api.getRiskHistory(
                bearer              = bearer(),
                page                = page,
                limit               = limit,
                journeyId           = journeyId,
                journeyClientId     = journeyClientId,
                isConfirmedIncident = isConfirmedIncident,
                startTime           = startTime,
                endTime             = endTime
            )
            // Cache in Room
            val entities = response.items.map { it.toEntity() }
            db.riskHistoryDao().insertAll(entities)
            // Enforce local retention limits
            db.riskHistoryDao().enforceRetentionLimit(RISK_HISTORY_RETENTION_LIMIT)
            db.riskHistoryDao().enforceConfirmedRetentionLimit(CONFIRMED_INCIDENT_RETENTION_LIMIT)
            response
        }.onFailure { e ->
            Log.e(TAG, "fetchAndCacheHistory failed: ${e.message}")
        }
    }

    /**
     * Read a page directly from the local Room cache (offline fallback).
     *
     * @param page  1-based page number.
     * @param limit Rows per page.
     * @param isConfirmedIncident  Nullable filter; when null returns all rows.
     */
    suspend fun getLocalHistory(
        page: Int = 1,
        limit: Int = 20,
        isConfirmedIncident: Boolean? = null
    ): List<RiskHistoryEntry> = withContext(Dispatchers.IO) {
        val offset = (page - 1) * limit
        when (isConfirmedIncident) {
            true  -> db.riskHistoryDao().getConfirmed()
                         .drop(offset).take(limit)
            false -> db.riskHistoryDao().getEstimates()
                         .drop(offset).take(limit)
            null  -> db.riskHistoryDao().getPage(limit, offset)
        }
    }

    // ---------------------------------------------------------------------------
    // Risk Trends — fetch (no local caching — computed on demand)
    // ---------------------------------------------------------------------------

    /**
     * Fetch aggregated risk trends from the backend for the given [timeframe].
     *
     * Trend data is NOT cached locally because it is cheap to recompute and
     * can be stale quickly.  Callers may fall back to [computeLocalTrends].
     *
     * @param timeframe  One of "24h", "7d", "30d", "all".
     */
    suspend fun fetchTrends(
        timeframe: String = "7d",
        journeyId: Int? = null
    ): Result<RiskTrendsOut> = withContext(Dispatchers.IO) {
        runCatching {
            api.getRiskTrends(
                bearer    = bearer(),
                timeframe = timeframe,
                journeyId = journeyId
            )
        }.onFailure { e ->
            Log.e(TAG, "fetchTrends failed: ${e.message}")
        }
    }

    /**
     * Compute a lightweight local trend summary from the Room cache.
     * Used when the device is offline.
     *
     * The result mirrors the shape of [RiskTrendSummary] but is computed in
     * a single O(N) pass over [RiskTrendPoint] rows — no full entity loads.
     *
     * @param timeframe  "24h" | "7d" | "30d" | "all"
     * @return  [LocalTrendSummary] or null if no data exists in the window.
     */
    suspend fun computeLocalTrends(timeframe: String = "7d"): LocalTrendSummary? =
        withContext(Dispatchers.IO) {
            val nowMs = System.currentTimeMillis()
            val fromMs = when (timeframe) {
                "24h" -> nowMs - 24L * 3_600_000
                "7d"  -> nowMs - 7L * 86_400_000
                "30d" -> nowMs - 30L * 86_400_000
                else  -> 0L
            }
            val points = db.riskHistoryDao().queryTrendWindow(fromMs, nowMs)
            if (points.isEmpty()) return@withContext null

            // Single-pass aggregation
            var sum = 0f
            var max = Float.MIN_VALUE
            var confirmedCount = 0
            val levelCounts = mutableMapOf<String, Int>()

            for (p in points) {
                sum += p.riskScore
                if (p.riskScore > max) max = p.riskScore
                if (p.isConfirmedIncident) confirmedCount++
                levelCounts[p.riskLevel] = (levelCounts[p.riskLevel] ?: 0) + 1
            }
            val avg = sum / points.size
            val predominantLevel = levelCounts.maxByOrNull { it.value }?.key ?: "NORMAL"
            val durationHours = ((nowMs - fromMs) / 3_600_000.0).coerceAtLeast(1.0)
            val highRiskCount = points.count { it.riskScore >= 0.6f }

            LocalTrendSummary(
                totalAssessments         = points.size,
                confirmedIncidentsCount  = confirmedCount,
                averageRiskScore         = avg,
                maxRiskScore             = max,
                riskVelocityPerHour      = points.size / durationHours,
                highRiskIntervalsCount   = highRiskCount,
                predominantRiskLevel     = predominantLevel,
                timeframe                = timeframe,
                fromMs                   = fromMs,
                toMs                     = nowMs
            )
        }

    // ---------------------------------------------------------------------------
    // Monitoring Config — fetch & cache
    // ---------------------------------------------------------------------------

    /**
     * Fetch the monitoring configuration from the backend and cache it in Room.
     *
     * On success the single-row [MonitoringConfigCache] table is updated.
     * On failure callers should fall back to [getCachedMonitoringConfig].
     */
    suspend fun fetchAndCacheMonitoringConfig(): Result<MonitoringConfigOut> =
        withContext(Dispatchers.IO) {
            runCatching {
                val out = api.getMonitoringConfig(bearer())
                db.monitoringConfigDao().upsert(out.toEntity())
                out
            }.onFailure { e ->
                Log.e(TAG, "fetchAndCacheMonitoringConfig failed: ${e.message}")
            }
        }

    /**
     * Update the monitoring profile on the backend and refresh the local cache.
     *
     * @param profile  One of BATTERY_SAVER | BALANCED | HIGH_VIGILANCE | CUSTOM.
     */
    suspend fun updateMonitoringProfile(
        profile: String,
        idleIntervalS: Int? = null,
        journeyIntervalS: Int? = null,
        deviatedIntervalS: Int? = null,
        nightIntervalS: Int? = null,
        retentionDays: Int? = null
    ): Result<MonitoringConfigOut> = withContext(Dispatchers.IO) {
        runCatching {
            val body = MonitoringConfigIn(
                profile           = profile,
                idleIntervalS     = idleIntervalS,
                journeyIntervalS  = journeyIntervalS,
                deviatedIntervalS = deviatedIntervalS,
                nightIntervalS    = nightIntervalS,
                retentionDays     = retentionDays
            )
            val out = api.updateMonitoringConfig(bearer(), body)
            db.monitoringConfigDao().upsert(out.toEntity())
            out
        }.onFailure { e ->
            Log.e(TAG, "updateMonitoringProfile failed: ${e.message}")
        }
    }

    /** Return the most-recently cached [MonitoringConfigCache], or null if never fetched. */
    suspend fun getCachedMonitoringConfig(): MonitoringConfigCache? =
        withContext(Dispatchers.IO) { db.monitoringConfigDao().get() }

    /** Observe the cached monitoring config reactively. */
    fun observeMonitoringConfig(): Flow<MonitoringConfigCache?> =
        db.monitoringConfigDao().observe()

    // ---------------------------------------------------------------------------
    // Privacy — delete history
    // ---------------------------------------------------------------------------

    /**
     * Delete risk history via the backend API, then sync the local Room cache
     * to match.
     *
     * When offline the deletion is applied locally only; the backend is NOT
     * updated until the next sync.  Confirmed incidents are always preserved
     * unless [purgeAll] is true.
     *
     * @param keepConfirmedIncidents  When true, only estimated-risk rows are deleted.
     * @param purgeAll                When true, ALL rows including confirmed incidents
     *                                are deleted (irreversible).
     */
    suspend fun deleteHistory(
        keepConfirmedIncidents: Boolean = true,
        purgeAll: Boolean = false,
        journeyId: Int? = null,
        beforeDate: String? = null
    ): Result<HistoryDeleteOut> = withContext(Dispatchers.IO) {
        runCatching {
            val out = api.deleteRiskHistory(
                bearer                 = bearer(),
                keepConfirmedIncidents = keepConfirmedIncidents,
                purgeAll               = purgeAll,
                journeyId              = journeyId,
                beforeDate             = beforeDate
            )
            // Mirror backend deletion locally
            when {
                purgeAll               -> db.riskHistoryDao().purgeAll()
                keepConfirmedIncidents -> db.riskHistoryDao().deleteNonConfirmed()
                else                   -> db.riskHistoryDao().purgeAll()
            }
            out
        }.onFailure { e ->
            Log.e(TAG, "deleteHistory failed: ${e.message}")
            // Offline fallback — apply locally so the UI reflects the user's intent
            if (purgeAll) db.riskHistoryDao().purgeAll()
            else if (keepConfirmedIncidents) db.riskHistoryDao().deleteNonConfirmed()
        }
    }

    // ---------------------------------------------------------------------------
    // Retention pruning
    // ---------------------------------------------------------------------------

    /**
     * Ask the backend to prune old non-confirmed records beyond the retention
     * window and mirror the prune locally.
     *
     * @param retentionDaysOverride  Optional override (null = use server default).
     */
    suspend fun pruneRetention(retentionDaysOverride: Int? = null): Result<RetentionPruneOut> =
        withContext(Dispatchers.IO) {
            runCatching {
                val out = api.pruneRetention(bearer(), retentionDaysOverride)
                // Mirror locally: prune anything older than the backend's cutoff
                val retentionDays = retentionDaysOverride ?: out.retentionDays
                val cutoffMs = System.currentTimeMillis() - retentionDays * 86_400_000L
                db.riskHistoryDao().pruneOldNonConfirmed(cutoffMs)
                out
            }.onFailure { e ->
                Log.e(TAG, "pruneRetention failed: ${e.message}")
            }
        }

    // ---------------------------------------------------------------------------
    // Reactive observables
    // ---------------------------------------------------------------------------

    /** Observe the latest risk history entry (any classification). */
    fun observeLatestEntry(): Flow<RiskHistoryEntry?> =
        db.riskHistoryDao().observeLatestEntry()

    /** Observe the latest confirmed incident. */
    fun observeLatestConfirmedIncident(): Flow<RiskHistoryEntry?> =
        db.riskHistoryDao().observeLatestConfirmedIncident()

    // ---------------------------------------------------------------------------
    // Helper extension — map MonitoringConfigOut → MonitoringConfigCache
    // ---------------------------------------------------------------------------

    private fun MonitoringConfigOut.toEntity(): MonitoringConfigCache =
        MonitoringConfigCache(
            userId                  = 0,
            profile                 = profile,
            journeyState            = journeyState,
            currentPollingIntervalS = currentPollingIntervalS,
            idleIntervalS           = idleIntervalS,
            journeyIntervalS        = journeyIntervalS,
            deviatedIntervalS       = deviatedIntervalS,
            nightIntervalS          = nightIntervalS,
            retentionDays           = retentionDays,
            sensorDutyJson          = sensorDuty.entries
                                          .joinToString(",", "{", "}") { (k, v) ->
                                              "\"$k\":$v"
                                          },
            cachedAt                = System.currentTimeMillis()
        )
}

// ---------------------------------------------------------------------------
// Local trend summary (offline fallback)
// ---------------------------------------------------------------------------

/**
 * Lightweight offline trend summary computed from Room's [risk_history] table.
 * This is a simplified version of the backend's [RiskTrendSummary]; it is only
 * used when the device has no network connectivity.
 */
data class LocalTrendSummary(
    val totalAssessments: Int,
    val confirmedIncidentsCount: Int,
    val averageRiskScore: Float,
    val maxRiskScore: Float,
    val riskVelocityPerHour: Double,
    val highRiskIntervalsCount: Int,
    val predominantRiskLevel: String,
    val timeframe: String,
    val fromMs: Long,
    val toMs: Long
)
