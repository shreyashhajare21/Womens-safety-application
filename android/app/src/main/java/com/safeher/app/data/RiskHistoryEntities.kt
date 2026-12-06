package com.safeher.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Maximum number of non-confirmed risk history rows kept locally.
 *  Older non-confirmed rows are pruned to stay under this limit. */
const val RISK_HISTORY_RETENTION_LIMIT = 500

/** Maximum number of confirmed-incident rows kept locally. */
const val CONFIRMED_INCIDENT_RETENTION_LIMIT = 100

/**
 * Local mirror of a risk assessment or confirmed incident synced from the backend
 * (`GET /risk/history`). Rows are keyed by server-assigned [id]; the REPLACE
 * conflict strategy ensures that re-syncing the same record updates it in place.
 *
 * Storage policy:
 *  - Non-confirmed rows: keep at most [RISK_HISTORY_RETENTION_LIMIT] (prune oldest first).
 *  - Confirmed-incident rows: keep at most [CONFIRMED_INCIDENT_RETENTION_LIMIT].
 */
@Entity(
    tableName = "risk_history",
    indices = [
        Index("timestamp"),
        Index("isConfirmedIncident"),
        Index("journeyClientId"),
        Index("syncedAt")
    ]
)
data class RiskHistoryEntry(
    /** Server-assigned primary key. */
    @PrimaryKey val id: Int,

    /** Client-side UUID that was submitted with the original assessment, if any. */
    val clientId: String?,

    /** Assessment epoch-milliseconds (converted from backend ISO 8601 string). */
    val timestamp: Long,

    /** Raw 0-1 risk score. */
    val riskScore: Float,

    /** Textual level: NORMAL | SLIGHTLY_UNUSUAL | ELEVATED_RISK | HIGH_RISK | CRITICAL */
    val riskLevel: String,

    /** Broad category: LOW | MODERATE | HIGH | CRITICAL */
    val riskCategory: String,

    /** True when the backend has classified this as a confirmed safety incident. */
    val isConfirmedIncident: Boolean,

    /** Backend classification string: ESTIMATED_RISK_ASSESSMENT | CONFIRMED_INCIDENT */
    val eventClassification: String,

    /** Server-assigned journey ID, if this assessment was tied to an active journey. */
    val journeyId: Int?,

    /** Client-side journey UUID. */
    val journeyClientId: String?,

    /** WGS-84 latitude of the assessment location, null when not available. */
    val lat: Double?,

    /** WGS-84 longitude of the assessment location, null when not available. */
    val lng: Double?,

    /** JSON array of contributing risk factor objects (name, value, level). */
    val factorsJson: String,

    /** Human-readable explanation returned by the backend. */
    val summaryExplanation: String,

    /** Optional safety disclaimer text. */
    val safetyDisclaimer: String?,

    /** JSON object with data-quality metadata (status, confidence_score, …). */
    val dataQualityJson: String?,

    /** Wall-clock time (epoch ms) when this row was written/refreshed locally. */
    val syncedAt: Long = System.currentTimeMillis()
)

/**
 * Lightweight row returned by the trend-window query.
 * Only the fields needed for trend computation are fetched, keeping the query fast.
 */
data class RiskTrendPoint(
    val id: Int,
    val timestamp: Long,
    val riskScore: Float,
    val riskLevel: String,
    val isConfirmedIncident: Boolean,
    val journeyClientId: String?
)
