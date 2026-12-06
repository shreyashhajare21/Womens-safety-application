package com.safeher.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * DAO for [RiskHistoryEntry] — the local mirror of backend `GET /risk/history`.
 *
 * All write operations use [OnConflictStrategy.REPLACE] so that a re-sync of the
 * same server ID simply updates the existing row.
 */
@Dao
interface RiskHistoryDao {

    // -------------------------------------------------------------------------
    // Writes
    // -------------------------------------------------------------------------

    /** Insert or update a single history entry. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: RiskHistoryEntry)

    /** Insert or update a batch of history entries (used during bulk sync). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<RiskHistoryEntry>)

    // -------------------------------------------------------------------------
    // Paginated reads — ordered newest-first
    // -------------------------------------------------------------------------

    /**
     * Return a single page of all history entries, ordered by [timestamp] DESC.
     *
     * @param limit  Number of rows per page.
     * @param offset Row offset (page * limit).
     */
    @Query(
        """
        SELECT * FROM risk_history
        ORDER BY timestamp DESC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getPage(limit: Int, offset: Int): List<RiskHistoryEntry>

    /**
     * Reactive variant of [getPage] — emits a new list whenever the underlying
     * table changes.  The caller should use `flatMapLatest` to swap pages.
     */
    @Query(
        """
        SELECT * FROM risk_history
        ORDER BY timestamp DESC
        LIMIT :limit OFFSET :offset
        """
    )
    fun observePage(limit: Int, offset: Int): Flow<List<RiskHistoryEntry>>

    // -------------------------------------------------------------------------
    // Counts
    // -------------------------------------------------------------------------

    /** Total number of rows in the table (confirmed + non-confirmed). */
    @Query("SELECT COUNT(*) FROM risk_history")
    suspend fun totalCount(): Int

    /** Reactive total count. */
    @Query("SELECT COUNT(*) FROM risk_history")
    fun observeTotalCount(): Flow<Int>

    /** Number of rows where [RiskHistoryEntry.isConfirmedIncident] is true. */
    @Query("SELECT COUNT(*) FROM risk_history WHERE isConfirmedIncident = 1")
    suspend fun confirmedCount(): Int

    /** Number of non-confirmed (estimated) rows. */
    @Query("SELECT COUNT(*) FROM risk_history WHERE isConfirmedIncident = 0")
    suspend fun estimateCount(): Int

    // -------------------------------------------------------------------------
    // Filtered reads
    // -------------------------------------------------------------------------

    /** All confirmed-incident rows, newest first. */
    @Query(
        """
        SELECT * FROM risk_history
        WHERE isConfirmedIncident = 1
        ORDER BY timestamp DESC
        """
    )
    suspend fun getConfirmed(): List<RiskHistoryEntry>

    /** All non-confirmed (estimated) rows, newest first. */
    @Query(
        """
        SELECT * FROM risk_history
        WHERE isConfirmedIncident = 0
        ORDER BY timestamp DESC
        """
    )
    suspend fun getEstimates(): List<RiskHistoryEntry>

    /** All entries associated with a particular journey (by client UUID). */
    @Query(
        """
        SELECT * FROM risk_history
        WHERE journeyClientId = :journeyClientId
        ORDER BY timestamp ASC
        """
    )
    suspend fun getByJourney(journeyClientId: String): List<RiskHistoryEntry>

    /**
     * Lightweight trend-window query.  Fetches only the columns needed for
     * trend computation ([RiskTrendPoint]) within the given epoch-ms window.
     *
     * @param fromMs  Inclusive start of the window (epoch milliseconds).
     * @param toMs    Inclusive end of the window (epoch milliseconds).
     */
    @Query(
        """
        SELECT id, timestamp, riskScore, riskLevel, isConfirmedIncident, journeyClientId
        FROM risk_history
        WHERE timestamp BETWEEN :fromMs AND :toMs
        ORDER BY timestamp ASC
        """
    )
    suspend fun queryTrendWindow(fromMs: Long, toMs: Long): List<RiskTrendPoint>

    // -------------------------------------------------------------------------
    // Privacy & retention deletes
    // -------------------------------------------------------------------------

    /**
     * Delete all non-confirmed rows (privacy wipe).
     * Confirmed incidents are preserved so that safety records are not lost.
     */
    @Query("DELETE FROM risk_history WHERE isConfirmedIncident = 0")
    suspend fun deleteNonConfirmed()

    /** Delete every row in the table (full purge — used by "delete all history"). */
    @Query("DELETE FROM risk_history")
    suspend fun purgeAll()

    /**
     * Retention pruning: delete non-confirmed rows whose [RiskHistoryEntry.timestamp]
     * is older than [cutoffMs] (epoch milliseconds).
     *
     * The SQL sub-select ensures we only touch non-confirmed rows beyond the cutoff,
     * leaving confirmed incidents and recent estimates intact.
     *
     * @param cutoffMs  Rows with `timestamp < cutoffMs` are eligible for deletion.
     */
    @Query(
        """
        DELETE FROM risk_history
        WHERE isConfirmedIncident = 0
          AND timestamp < :cutoffMs
        """
    )
    suspend fun pruneOldNonConfirmed(cutoffMs: Long)

    /**
     * Enforce the local [RISK_HISTORY_RETENTION_LIMIT] for non-confirmed rows.
     * Deletes the oldest non-confirmed rows so that only [keepCount] remain.
     *
     * Called after every bulk insert to prevent unbounded growth.
     *
     * @param keepCount Maximum number of non-confirmed rows to retain.
     */
    @Query(
        """
        DELETE FROM risk_history
        WHERE isConfirmedIncident = 0
          AND id NOT IN (
              SELECT id FROM risk_history
              WHERE isConfirmedIncident = 0
              ORDER BY timestamp DESC
              LIMIT :keepCount
          )
        """
    )
    suspend fun enforceRetentionLimit(keepCount: Int = RISK_HISTORY_RETENTION_LIMIT)

    /**
     * Enforce the local [CONFIRMED_INCIDENT_RETENTION_LIMIT] for confirmed rows.
     *
     * @param keepCount Maximum number of confirmed-incident rows to retain.
     */
    @Query(
        """
        DELETE FROM risk_history
        WHERE isConfirmedIncident = 1
          AND id NOT IN (
              SELECT id FROM risk_history
              WHERE isConfirmedIncident = 1
              ORDER BY timestamp DESC
              LIMIT :keepCount
          )
        """
    )
    suspend fun enforceConfirmedRetentionLimit(keepCount: Int = CONFIRMED_INCIDENT_RETENTION_LIMIT)

    // -------------------------------------------------------------------------
    // Reactive observables
    // -------------------------------------------------------------------------

    /** Emits the latest confirmed incident row whenever the table changes. */
    @Query(
        """
        SELECT * FROM risk_history
        WHERE isConfirmedIncident = 1
        ORDER BY timestamp DESC
        LIMIT 1
        """
    )
    fun observeLatestConfirmedIncident(): Flow<RiskHistoryEntry?>

    /** Emits the most-recently synced row (any classification). */
    @Query(
        """
        SELECT * FROM risk_history
        ORDER BY syncedAt DESC
        LIMIT 1
        """
    )
    fun observeLatestEntry(): Flow<RiskHistoryEntry?>
}
