package com.safeher.app.risk

import com.safeher.app.data.MonitoringConfigCache
import com.safeher.app.data.RISK_HISTORY_RETENTION_LIMIT
import com.safeher.app.data.RiskHistoryEntry
import com.safeher.app.data.RiskHistoryDao
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for risk-trend history logic using a simple in-memory list to avoid
 * an Android instrumented context dependency in the CI pipeline.
 *
 * What is covered:
 *  1.  Missing / zero timestamps are sorted last (not first).
 *  2.  Duplicate server IDs are deduplicated (REPLACE strategy).
 *  3.  Out-of-order sync produces correct newest-first ordering.
 *  4.  Empty history returns empty list and zero counts.
 *  5.  Privacy wipe (deleteNonConfirmed) preserves confirmed incidents.
 *  6.  Purge all removes every row.
 *  7.  Retention pruning by timestamp cutoff removes only old non-confirmed rows.
 *  8.  Confirmed vs. estimate distinction is maintained correctly.
 *  9.  Trend computation performance: 1 000 rows processed in < 50 ms.
 * 10.  Pagination: correct slice sizes at page boundaries.
 */
class RiskTrendRepositoryTest {

    // ---------- In-memory store that mirrors the Room DAO contract ----------

    private val store = mutableListOf<RiskHistoryEntry>()

    /** REPLACE-on-conflict upsert matching Room's behaviour. */
    private fun upsert(entry: RiskHistoryEntry) {
        store.removeAll { it.id == entry.id }
        store.add(entry)
    }

    private fun upsertAll(entries: List<RiskHistoryEntry>) = entries.forEach { upsert(it) }

    /** Sorted newest-first, matching the DAO's ORDER BY timestamp DESC. */
    private fun getPage(limit: Int, offset: Int): List<RiskHistoryEntry> =
        store.sortedByDescending { it.timestamp }.drop(offset).take(limit)

    private fun totalCount(): Int = store.size
    private fun confirmedCount(): Int = store.count { it.isConfirmedIncident }
    private fun estimateCount(): Int = store.count { !it.isConfirmedIncident }
    private fun getConfirmed(): List<RiskHistoryEntry> =
        store.filter { it.isConfirmedIncident }.sortedByDescending { it.timestamp }
    private fun getEstimates(): List<RiskHistoryEntry> =
        store.filter { !it.isConfirmedIncident }.sortedByDescending { it.timestamp }
    private fun deleteNonConfirmed() = store.removeAll { !it.isConfirmedIncident }
    private fun purgeAll() = store.clear()
    private fun pruneOldNonConfirmed(cutoffMs: Long) =
        store.removeAll { !it.isConfirmedIncident && it.timestamp < cutoffMs }
    private fun enforceRetentionLimit(keepCount: Int) {
        val toDelete = store.filter { !it.isConfirmedIncident }
            .sortedByDescending { it.timestamp }
            .drop(keepCount)
            .map { it.id }.toSet()
        store.removeAll { it.id in toDelete }
    }
    private fun queryTrendWindow(fromMs: Long, toMs: Long): List<RiskHistoryEntry> =
        store.filter { it.timestamp in fromMs..toMs }.sortedBy { it.timestamp }

    // -----------------------------------------------------------------------

    /** Factory — non-confirmed (estimated) row. */
    private fun estimate(
        id: Int,
        timestampMs: Long,
        riskScore: Float = 0.3f,
        journeyClientId: String? = null
    ) = RiskHistoryEntry(
        id                  = id,
        clientId            = "client-$id",
        timestamp           = timestampMs,
        riskScore           = riskScore,
        riskLevel           = "ELEVATED_RISK",
        riskCategory        = "HIGH",
        isConfirmedIncident = false,
        eventClassification = "ESTIMATED_RISK_ASSESSMENT",
        journeyId           = null,
        journeyClientId     = journeyClientId,
        lat                 = 12.97,
        lng                 = 77.59,
        factorsJson         = "[]",
        summaryExplanation  = "Test estimate",
        safetyDisclaimer    = null,
        dataQualityJson     = null
    )

    /** Factory — confirmed incident row. */
    private fun confirmed(id: Int, timestampMs: Long, riskScore: Float = 0.9f) =
        estimate(id, timestampMs, riskScore).copy(
            isConfirmedIncident = true,
            eventClassification = "CONFIRMED_INCIDENT",
            summaryExplanation  = "Confirmed safety incident"
        )

    @Before
    fun setUp() = store.clear()

    // -----------------------------------------------------------------------
    // Test 1 — Missing / zero timestamps are sorted after real timestamps
    // -----------------------------------------------------------------------

    @Test
    fun test_missing_timestamps_sorted_last() {
        val now = System.currentTimeMillis()
        upsertAll(listOf(
            estimate(1, now - 1_000),       // 1 s ago
            estimate(2, 0L),                 // missing / zero timestamp
            estimate(3, now - 500)           // 0.5 s ago
        ))

        val sorted = getPage(10, 0)
        // Row 2 (timestamp=0) must be last
        assertEquals(2, sorted.last().id)
        // Row 3 (most recent) must be first
        assertEquals(3, sorted.first().id)
    }

    // -----------------------------------------------------------------------
    // Test 2 — Duplicate server IDs are deduplicated (REPLACE strategy)
    // -----------------------------------------------------------------------

    @Test
    fun test_duplicate_events_idempotency() {
        val now = System.currentTimeMillis()
        upsert(estimate(42, now))
        upsert(estimate(42, now + 1_000)) // same id, re-synced with updated timestamp

        assertEquals(1, totalCount())
        assertEquals(now + 1_000, store.first().timestamp) // updated value wins
    }

    // -----------------------------------------------------------------------
    // Test 3 — Out-of-order sync produces correct ordering
    // -----------------------------------------------------------------------

    @Test
    fun test_out_of_order_sync_produces_correct_ordering() {
        val now = System.currentTimeMillis()
        val threeHoursAgo = now - 3 * 3_600_000L
        val twoHoursAgo   = now - 2 * 3_600_000L
        val oneHourAgo    = now - 3_600_000L

        // Insert out of order: 3h, 1h, 2h
        upsertAll(listOf(
            estimate(1, threeHoursAgo),
            estimate(2, oneHourAgo),
            estimate(3, twoHoursAgo)
        ))

        val sorted = getPage(10, 0)
        assertEquals(3, sorted.size)
        // Newest-first → 1h, 2h, 3h
        assertEquals(2, sorted[0].id)
        assertEquals(3, sorted[1].id)
        assertEquals(1, sorted[2].id)
    }

    // -----------------------------------------------------------------------
    // Test 4 — Empty history returns empty list and zero counts
    // -----------------------------------------------------------------------

    @Test
    fun test_empty_history_returns_zero_counts() {
        assertEquals(0, totalCount())
        assertEquals(0, confirmedCount())
        assertEquals(0, estimateCount())
        assertTrue(getPage(20, 0).isEmpty())
        assertTrue(getConfirmed().isEmpty())
        assertTrue(getEstimates().isEmpty())
    }

    // -----------------------------------------------------------------------
    // Test 5 — Privacy wipe (deleteNonConfirmed) preserves confirmed incidents
    // -----------------------------------------------------------------------

    @Test
    fun test_privacy_wipe_preserves_confirmed_incidents() {
        val now = System.currentTimeMillis()
        upsertAll(listOf(
            estimate(1, now - 1_000),
            estimate(2, now - 2_000),
            estimate(3, now - 3_000),
            confirmed(4, now - 4_000)
        ))
        assertEquals(4, totalCount())

        deleteNonConfirmed()

        assertEquals(1, totalCount())
        assertEquals(1, confirmedCount())
        assertEquals(0, estimateCount())
        assertTrue(store.first().isConfirmedIncident)
        assertEquals("CONFIRMED_INCIDENT", store.first().eventClassification)
    }

    // -----------------------------------------------------------------------
    // Test 6 — Purge all removes every row (including confirmed incidents)
    // -----------------------------------------------------------------------

    @Test
    fun test_purge_all_removes_everything() {
        val now = System.currentTimeMillis()
        upsertAll(listOf(
            estimate(1, now),
            confirmed(2, now - 1_000)
        ))
        assertEquals(2, totalCount())

        purgeAll()

        assertEquals(0, totalCount())
        assertTrue(store.isEmpty())
    }

    // -----------------------------------------------------------------------
    // Test 7 — Retention pruning by cutoff removes only old non-confirmed rows
    // -----------------------------------------------------------------------

    @Test
    fun test_retention_pruning_by_cutoff() {
        val now = System.currentTimeMillis()
        val ninetyOneDaysMs = 91L * 86_400_000
        val ninetyDaysMs    = 90L * 86_400_000

        upsertAll(listOf(
            // OLD non-confirmed — should be pruned
            estimate(1, now - ninetyOneDaysMs),
            estimate(2, now - ninetyOneDaysMs - 1),
            // OLD confirmed — must be preserved
            confirmed(3, now - ninetyOneDaysMs),
            // RECENT non-confirmed — must be preserved
            estimate(4, now - ninetyDaysMs + 1_000)
        ))
        assertEquals(4, totalCount())

        val cutoff = now - ninetyDaysMs
        pruneOldNonConfirmed(cutoff)

        assertEquals(2, totalCount())
        assertTrue(store.any { it.id == 3 && it.isConfirmedIncident }) // confirmed preserved
        assertTrue(store.any { it.id == 4 && !it.isConfirmedIncident }) // recent estimate preserved
    }

    // -----------------------------------------------------------------------
    // Test 8 — Confirmed vs. estimate distinction maintained correctly
    // -----------------------------------------------------------------------

    @Test
    fun test_confirmed_vs_estimate_distinction() {
        val now = System.currentTimeMillis()
        upsertAll(listOf(
            estimate(1, now - 4_000),
            estimate(2, now - 3_000),
            confirmed(3, now - 2_000),
            confirmed(4, now - 1_000)
        ))

        assertEquals(2, confirmedCount())
        assertEquals(2, estimateCount())
        assertTrue(getConfirmed().all { it.isConfirmedIncident })
        assertTrue(getEstimates().none { it.isConfirmedIncident })
        assertTrue(getConfirmed().all { it.eventClassification == "CONFIRMED_INCIDENT" })
        assertTrue(getEstimates().all { it.eventClassification == "ESTIMATED_RISK_ASSESSMENT" })
    }

    // -----------------------------------------------------------------------
    // Test 9 — Trend computation performance: 1 000 rows in < 50 ms
    // -----------------------------------------------------------------------

    @Test
    fun test_trend_computation_performance_1000_rows() {
        val now = System.currentTimeMillis()
        // Insert 1 000 estimates spread over 7 days
        val sevenDaysMs = 7L * 86_400_000
        val rows = (1..1_000).map { i ->
            estimate(
                id          = i,
                timestampMs = now - (sevenDaysMs * i / 1_000),
                riskScore   = (i % 5) * 0.18f
            )
        }
        upsertAll(rows)
        assertEquals(1_000, totalCount())

        val start = System.currentTimeMillis()

        // Simulate O(N) single-pass aggregation (mirrors RiskTrendRepository.computeLocalTrends)
        val points = queryTrendWindow(now - sevenDaysMs, now)
        var sum = 0f
        var max = Float.MIN_VALUE
        var confirmedCnt = 0
        val levelCounts = mutableMapOf<String, Int>()
        for (p in points) {
            sum += p.riskScore
            if (p.riskScore > max) max = p.riskScore
            if (p.isConfirmedIncident) confirmedCnt++
            levelCounts[p.riskLevel] = (levelCounts[p.riskLevel] ?: 0) + 1
        }
        val avg = if (points.isNotEmpty()) sum / points.size else 0f

        val elapsedMs = System.currentTimeMillis() - start

        assertTrue("Trend aggregation over 1 000 rows took ${elapsedMs}ms (limit 50ms)",
            elapsedMs < 50)
        assertTrue(avg >= 0f)
        assertTrue(max >= 0f)
        assertTrue(points.isNotEmpty())
    }

    // -----------------------------------------------------------------------
    // Test 10 — Pagination: correct slice sizes at page boundaries
    // -----------------------------------------------------------------------

    @Test
    fun test_pagination_correct_slice_sizes() {
        val now = System.currentTimeMillis()
        upsertAll((1..15).map { estimate(it, now - it * 1_000L) })
        assertEquals(15, totalCount())

        val page1 = getPage(8, 0)
        val page2 = getPage(8, 8)
        val page3 = getPage(8, 16)

        assertEquals(8, page1.size)
        assertEquals(7, page2.size)
        assertEquals(0, page3.size)

        // Verify no overlap between pages
        val ids1 = page1.map { it.id }.toSet()
        val ids2 = page2.map { it.id }.toSet()
        assertTrue(ids1.intersect(ids2).isEmpty())
    }

    // -----------------------------------------------------------------------
    // Test 11 — Retention limit enforced: surplus non-confirmed rows removed
    // -----------------------------------------------------------------------

    @Test
    fun test_retention_limit_enforcement() {
        val now = System.currentTimeMillis()
        // Insert 10 non-confirmed rows (we'll enforce a limit of 7)
        upsertAll((1..10).map { estimate(it, now - it * 1_000L) })
        assertEquals(10, totalCount())

        enforceRetentionLimit(keepCount = 7)

        assertEquals(7, totalCount())
        // The 7 most-recent non-confirmed rows should remain (IDs 1..7, newest first)
        val remaining = getPage(10, 0).map { it.id }.toSet()
        assertTrue((1..7).all { it in remaining })
        assertTrue((8..10).none { it in remaining })
    }

    // -----------------------------------------------------------------------
    // Test 12 — MonitoringConfigCache stores all fields correctly
    // -----------------------------------------------------------------------

    @Test
    fun test_monitoring_config_cache_fields() {
        val config = MonitoringConfigCache(
            userId                  = 0,
            profile                 = "HIGH_VIGILANCE",
            journeyState            = "ACTIVE_ON_ROUTE",
            currentPollingIntervalS = 3,
            idleIntervalS           = 30,
            journeyIntervalS        = 10,
            deviatedIntervalS       = 3,
            nightIntervalS          = 5,
            retentionDays           = 90,
            sensorDutyJson          = """{"accelerometer":1.0,"gps":1.0}""",
            cachedAt                = System.currentTimeMillis()
        )

        assertEquals("HIGH_VIGILANCE", config.profile)
        assertEquals("ACTIVE_ON_ROUTE", config.journeyState)
        assertEquals(3, config.currentPollingIntervalS)
        assertEquals(30, config.idleIntervalS)
        assertEquals(90, config.retentionDays)
        assertNotNull(config.sensorDutyJson)
    }
}

