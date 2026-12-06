package com.safeher.app.data

import com.google.gson.annotations.SerializedName

// =============================================================================
// Risk History — GET /risk/history
// =============================================================================

/**
 * A single item in the paginated risk-history response.
 * Field names use snake_case to match the backend Pydantic schema; Gson's
 * [SerializedName] annotations handle the mapping.
 */
data class RiskHistoryItemOut(
    @SerializedName("id")                   val id: Int,
    @SerializedName("client_id")            val clientId: String?,
    @SerializedName("timestamp")            val timestamp: String,          // ISO 8601
    @SerializedName("risk_score")           val riskScore: Float,
    @SerializedName("risk_level")           val riskLevel: String,
    @SerializedName("risk_category")        val riskCategory: String,
    @SerializedName("is_confirmed_incident") val isConfirmedIncident: Boolean,
    @SerializedName("event_classification") val eventClassification: String,
    @SerializedName("journey_id")           val journeyId: Int?,
    @SerializedName("journey_client_id")    val journeyClientId: String?,
    @SerializedName("lat")                  val lat: Double?,
    @SerializedName("lng")                  val lng: Double?,
    @SerializedName("factors")              val factors: List<RiskFactorOut>,
    @SerializedName("summary_explanation")  val summaryExplanation: String,
    @SerializedName("safety_disclaimer")    val safetyDisclaimer: String?,
    @SerializedName("data_quality")         val dataQuality: DataQualityOut?
)

/** A single contributing risk factor returned in the history response. */
data class RiskFactorOut(
    @SerializedName("name")  val name: String,
    @SerializedName("value") val value: Double,
    @SerializedName("level") val level: String
)

/** Data-quality metadata attached to each assessment. */
data class DataQualityOut(
    @SerializedName("status")           val status: String,
    @SerializedName("confidence_score") val confidenceScore: Double,
    @SerializedName("missing_fields")   val missingFields: List<String> = emptyList(),
    @SerializedName("stale_fields")     val staleFields: List<String> = emptyList(),
    @SerializedName("notes")            val notes: List<String> = emptyList()
)

/**
 * Paginated wrapper returned by `GET /risk/history`.
 */
data class RiskHistoryPaginatedOut(
    @SerializedName("items")       val items: List<RiskHistoryItemOut>,
    @SerializedName("total")       val total: Int,
    @SerializedName("page")        val page: Int,
    @SerializedName("page_size")   val pageSize: Int,
    @SerializedName("total_pages") val totalPages: Int
)

// =============================================================================
// Risk Trends — GET /risk/trends
// =============================================================================

/**
 * A single time-bucket in the trends timeline.
 * [bucketStart] and [bucketEnd] are ISO 8601 strings.
 */
data class RiskTimelineBucket(
    @SerializedName("bucket_start")       val bucketStart: String,
    @SerializedName("bucket_end")         val bucketEnd: String,
    @SerializedName("average_risk_score") val averageRiskScore: Float,
    @SerializedName("max_risk_score")     val maxRiskScore: Float,
    @SerializedName("assessment_count")   val assessmentCount: Int,
    @SerializedName("confirmed_incidents") val confirmedIncidents: Int,
    @SerializedName("dominant_level")     val dominantLevel: String?
)

/** Per-journey statistics included in the trends response. */
data class JourneyTrendSummary(
    @SerializedName("journey_id")          val journeyId: Int,
    @SerializedName("journey_client_id")   val journeyClientId: String?,
    @SerializedName("started_at")          val startedAt: String,
    @SerializedName("average_risk_score")  val averageRiskScore: Float,
    @SerializedName("max_risk_score")      val maxRiskScore: Float,
    @SerializedName("assessment_count")    val assessmentCount: Int,
    @SerializedName("confirmed_incidents") val confirmedIncidents: Int,
    @SerializedName("risk_level")          val riskLevel: String
)

/** Human-readable narrative summary embedded in the trends response. */
data class RiskTrendSummary(
    @SerializedName("timeframe")             val timeframe: String,
    @SerializedName("total_assessments")     val totalAssessments: Int,
    @SerializedName("confirmed_incidents")   val confirmedIncidents: Int,
    @SerializedName("average_risk_score")    val averageRiskScore: Float,
    @SerializedName("max_risk_score")        val maxRiskScore: Float,
    @SerializedName("trend_direction")       val trendDirection: String,   // IMPROVING | WORSENING | STABLE
    @SerializedName("narrative")             val narrative: String
)

/**
 * Top-level response body for `GET /risk/trends`.
 *
 * @param timeframe          Requested timeframe: 24h | 7d | 30d | all
 * @param timelineBuckets    Ordered list of time-bucket aggregates.
 * @param journeyTrends      Per-journey summaries within the window.
 * @param summary            Human-readable trend narrative.
 */
data class RiskTrendsOut(
    @SerializedName("timeframe")         val timeframe: String,
    @SerializedName("from_timestamp")    val fromTimestamp: String,
    @SerializedName("to_timestamp")      val toTimestamp: String,
    @SerializedName("timeline_buckets")  val timelineBuckets: List<RiskTimelineBucket>,
    @SerializedName("journey_trends")    val journeyTrends: List<JourneyTrendSummary>,
    @SerializedName("summary")           val summary: RiskTrendSummary
)

// =============================================================================
// Monitoring Config — GET /monitoring/config  &  PUT /monitoring/config
// =============================================================================

/**
 * Response body for `GET /monitoring/config`.
 * Describes context-aware polling intervals for all journey states.
 */
data class MonitoringConfigOut(
    @SerializedName("profile")                   val profile: String,
    @SerializedName("journey_state")             val journeyState: String,
    @SerializedName("current_polling_interval_s") val currentPollingIntervalS: Int,
    @SerializedName("idle_interval_s")           val idleIntervalS: Int,
    @SerializedName("journey_interval_s")        val journeyIntervalS: Int,
    @SerializedName("deviated_interval_s")       val deviatedIntervalS: Int,
    @SerializedName("night_interval_s")          val nightIntervalS: Int,
    @SerializedName("retention_days")            val retentionDays: Int,
    @SerializedName("sensor_duty")               val sensorDuty: Map<String, Double>
)

/**
 * Request body for `PUT /monitoring/config`.
 *
 * Only [profile] is required; all other fields are optional overrides used
 * when [profile] is set to CUSTOM.
 */
data class MonitoringConfigIn(
    @SerializedName("profile")             val profile: String,
    @SerializedName("idle_interval_s")     val idleIntervalS: Int? = null,
    @SerializedName("journey_interval_s")  val journeyIntervalS: Int? = null,
    @SerializedName("deviated_interval_s") val deviatedIntervalS: Int? = null,
    @SerializedName("night_interval_s")    val nightIntervalS: Int? = null,
    @SerializedName("retention_days")      val retentionDays: Int? = null
)

// =============================================================================
// Privacy / Retention — DELETE /risk/history  &  POST /risk/retention/prune
// =============================================================================

/**
 * Response body for `DELETE /risk/history`.
 */
data class HistoryDeleteOut(
    @SerializedName("deleted_count")             val deletedCount: Int,
    @SerializedName("kept_confirmed_incidents")  val keptConfirmedIncidents: Int,
    @SerializedName("message")                   val message: String
)

/**
 * Response body for `POST /risk/retention/prune`.
 */
data class RetentionPruneOut(
    @SerializedName("pruned_count")    val prunedCount: Int,
    @SerializedName("remaining_count") val remainingCount: Int,
    @SerializedName("retention_days")  val retentionDays: Int,
    @SerializedName("message")         val message: String
)
