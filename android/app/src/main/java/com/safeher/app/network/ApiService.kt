package com.safeher.app.network

import retrofit2.http.*

// ---- request / response models (mirror backend/main.py pydantic schemas) ----

data class RegisterRequest(val name: String, val email: String, val password: String)
data class TokenResponse(val access_token: String, val token_type: String)
data class UserResponse(val id: Int, val name: String, val email: String, val is_admin: Boolean = false, val role: String = "user")
data class ContactRequest(
    val name: String,
    val phone: String,
    val country_code: String = "+91",
    val relationship: String = "Family",
    val priority: Int = 1,
    val is_selected: Boolean = true
)
data class ContactResponse(
    val id: Int,
    val name: String,
    val country_code: String = "+91",
    val phone: String,
    val phone_normalized: String? = null,
    val relationship: String = "Family",
    val priority: Int = 1,
    val is_selected: Boolean = true,
    val updated_at: String? = null
)
data class ContactSelectionRequest(val selected_ids: List<Int>)
data class EmergencyContactSettingsRequest(
    val emergency_calling_enabled: Boolean? = null,
    val call_priority_only: Boolean? = null,
    val call_confirmation_required: Boolean? = null,
    val location_sharing_enabled: Boolean? = null,
    val location_sharing_mode: String? = null,
    val include_live_tracking_link: Boolean? = null,
    val consent_accepted: Boolean? = null
)
data class EmergencyContactSettingsResponse(
    val emergency_calling_enabled: Boolean,
    val call_priority_only: Boolean,
    val call_confirmation_required: Boolean,
    val location_sharing_enabled: Boolean,
    val location_sharing_mode: String,
    val include_live_tracking_link: Boolean,
    val consent_accepted: Boolean,
    val consent_timestamp: String? = null,
    val privacy_policy_version: String,
    val privacy_notice: String
)
data class ContactTestRequest(
    val lat: Double? = null,
    val lng: Double? = null,
    val include_sample_location: Boolean = true
)
data class TestedContactItem(
    val id: Int,
    val name: String,
    val phone_normalized: String,
    val relationship: String,
    val priority: Int,
    val would_receive_sms: Boolean,
    val would_receive_call: Boolean
)
data class ContactTestResponse(
    val is_dry_run: Boolean,
    val real_alert_sent: Boolean,
    val status: String,
    val total_contacts: Int,
    val selected_count: Int,
    val primary_contact: TestedContactItem? = null,
    val tested_contacts: List<TestedContactItem> = emptyList(),
    val emergency_calling_enabled: Boolean,
    val location_sharing_enabled: Boolean,
    val location_sharing_mode: String,
    val consent_accepted: Boolean,
    val simulated_message_preview: String,
    val warnings: List<String> = emptyList()
)

data class LocationRequest(
    val lat: Double,
    val lng: Double,
    val speed_mps: Double = 0.0,
    val was_offline: Boolean = false,
    val timestamp: String? = null,
    val journey_client_id: String? = null,
    val client_id: String? = null,
    val accuracy_m: Double? = null,
    val sharing_session_id: String? = null
)

data class LocationShareStartRequest(
    val sos_alert_id: Int? = null,
    val duration_minutes: Int = 60,
    val update_interval_seconds: Int = 10,
    val reason: String = "emergency_sos",
    val lat: Double? = null,
    val lng: Double? = null,
    val accuracy_m: Double? = null,
    val speed_mps: Double = 0.0
)

data class LocationShareSessionResponse(
    val session_public_id: String,
    val status: String,
    val reason: String,
    val update_interval_seconds: Int,
    val created_at: String,
    val expires_at: String,
    val tracking_token: String? = null,
    val tracking_url: String? = null,
    val google_maps_url: String? = null,
    val last_lat: Double? = null,
    val last_lng: Double? = null,
    val last_accuracy_m: Double? = null,
    val last_location_at: String? = null
)

data class LocationShareStatusResponse(
    val active: Boolean,
    val session: LocationShareSessionResponse? = null
)

data class LocationShareUpdateRequest(
    val session_public_id: String? = null,
    val client_id: String? = null,
    val lat: Double,
    val lng: Double,
    val accuracy_m: Double? = null,
    val speed_mps: Double = 0.0,
    val was_offline: Boolean = false,
    val timestamp: String? = null,
    val reject_inaccurate: Boolean = true
)

data class LocationShareUpdateResponse(
    val accepted: Boolean,
    val session_active: Boolean,
    val status: String,
    val session_public_id: String? = null,
    val google_maps_url: String? = null,
    val warning: String? = null,
    val timestamp: String
)

data class LocationShareStopRequest(
    val session_public_id: String? = null,
    val resolution_status: String = "stopped"
)

data class LocationShareStopResponse(
    val stopped: Boolean,
    val session_public_id: String? = null,
    val stopped_sessions: Int? = null,
    val status: String
)

data class LocationShareRevokeResponse(
    val revoked: Boolean,
    val session_public_id: String,
    val status: String
)

data class SensorReadingRequest(
    val accel_mag: Double,
    val jerk: Double,
    val gyro_mag: Double,
    val step_freq: Double
)

data class RiskContextRequest(
    val lat: Double,
    val lng: Double,
    val hour: Int? = null,
    val stationary_seconds: Double = 0.0,
    val sensor: SensorReadingRequest? = null,
    val journey_id: Int? = null
)

data class RiskFactor(val name: String, val value: Double, val level: String)

data class DataQualityDto(
    val status: String,
    val confidence_score: Double,
    val missing_fields: List<String> = emptyList(),
    val stale_fields: List<String> = emptyList(),
    val notes: List<String> = emptyList()
)

data class RiskAssessmentResponse(
    val risk_score: Double,
    val risk_level: String,
    val factors: List<RiskFactor>,
    val explanation: String,
    val should_escalate: Boolean,
    val countdown_seconds: Int?,
    val assessment_timestamp: String? = null,
    val data_quality: DataQualityDto? = null,
    val mitigating_factors: List<String> = emptyList(),
    val escalating_factors: List<String> = emptyList(),
    val population_risk_score: Double? = null,
    val population_risk_level: String? = null,
    val personalized_anomaly_score: Double? = null,
    val personalized_anomaly_level: String? = null,
    val personalization_status: String? = null,
    val personalization_confidence: Double? = null,
    val is_routine_deviation: Boolean? = null,
    val routine_deviation_explanation: String? = null
)

data class SosRequest(
    val lat: Double?,
    val lng: Double?,
    val reason: String = "manual",
    val risk_score: Double = 0.0,
    val delivered_via: String = "network",
    val client_id: String? = null
)
data class SOSPreparedContactDto(
    val id: Int,
    val name: String,
    val phone_normalized: String,
    val relationship: String,
    val priority: Int,
    val status: String = "REQUIRES_USER_ACTION"
)

data class SosResponse(
    val id: Int,
    val client_id: String? = null,
    val lat: Double?,
    val lng: Double?,
    val reason: String,
    val risk_score: Double,
    val status: String,
    val delivered_via: String,
    val timestamp: String,
    val tracking_session_id: String? = null,
    val tracking_url: String? = null,
    val tracking_expires_at: String? = null,
    val google_maps_url: String? = null,
    val network_delivery_status: String = "pending",
    val network_delivery_verified: Boolean = false,
    val network_dispatch_attempts: Int = 0,
    val prepared_contacts: List<SOSPreparedContactDto> = emptyList()
)

data class SOSDeliveryStatusResponse(
    val alert_id: Int,
    val client_id: String? = null,
    val network_delivery_status: String,
    val network_delivery_verified: Boolean,
    val network_dispatch_attempts: Int,
    val dispatch_error: String? = null,
    val last_dispatch_attempt_at: String? = null,
    val prepared_contacts: List<SOSPreparedContactDto> = emptyList()
)

data class SOSRetryResponse(
    val alert_id: Int,
    val retried: Boolean,
    val already_dispatched: Boolean,
    val network_delivery_status: String,
    val network_delivery_verified: Boolean,
    val network_dispatch_attempts: Int,
    val detail: String
)
data class SosCancelRequest(val alert_id: Int)

data class JourneyStartRequest(
    val origin_lat: Double,
    val origin_lng: Double,
    val dest_lat: Double,
    val dest_lng: Double,
    val max_deviation_m: Double = 300.0,
    val client_id: String? = null
)
data class JourneyPingRequest(val journey_id: Int, val lat: Double, val lng: Double)
data class JourneyResponse(
    val id: Int,
    val client_id: String? = null,
    val status: String,
    val origin_lat: Double,
    val origin_lng: Double,
    val dest_lat: Double,
    val dest_lng: Double,
    val last_lat: Double?,
    val last_lng: Double?,
    val started_at: String
)

data class SyncBatchRequest(val locations: List<LocationRequest>, val sos_events: List<SosRequest>)
data class SyncBatchResponse(val synced_locations: Int, val synced_sos: Int)

data class DeviceTokenRequest(val token: String, val platform: String = "android")
data class DeviceTokenResponse(val id: Int? = null, val token: String? = null, val platform: String = "android")

data class RiskZoneResponse(
    val id: Long,
    val lat: Double,
    val lng: Double,
    val radius_m: Double,
    val risk_score: Double,
    val label: String
)

data class OfflineJourneyDto(
    val client_id: String,
    val origin_lat: Double,
    val origin_lng: Double,
    val dest_lat: Double,
    val dest_lng: Double,
    val status: String = "completed",
    val max_deviation_m: Double = 300.0,
    val last_lat: Double? = null,
    val last_lng: Double? = null
)

data class OfflineRiskEventDto(
    val client_id: String,
    val journey_client_id: String,
    val risk_score: Double,
    val risk_level: String,
    val event_type: String,
    val lat: Double,
    val lng: Double
)

data class OfflineRiskAssessmentDto(
    val client_id: String,
    val lat: Double,
    val lng: Double,
    val hour: Int,
    val risk_score: Double,
    val risk_level: String,
    val factors_json: String
)

data class OfflineEmergencyAlertDto(
    val client_id: String,
    val lat: Double?,
    val lng: Double?,
    val trigger_type: String,
    val risk_score: Double
)

data class OfflineBehaviorDto(
    val client_id: String,
    val lat: Double,
    val lng: Double,
    val hour_of_day: Int,
    val day_of_week: Int,
    val dwell_minutes: Double,
    val is_anomaly: Boolean
)

data class ComprehensiveSyncRequest(
    val journeys: List<OfflineJourneyDto> = emptyList(),
    val locations: List<LocationRequest> = emptyList(),
    val risk_events: List<OfflineRiskEventDto> = emptyList(),
    val risk_assessments: List<OfflineRiskAssessmentDto> = emptyList(),
    val emergency_alerts: List<OfflineEmergencyAlertDto> = emptyList(),
    val behavior_observations: List<OfflineBehaviorDto> = emptyList()
)

data class ComprehensiveSyncResponse(
    val synced_journeys: Int,
    val synced_locations: Int,
    val synced_risk_events: Int,
    val synced_assessments: Int,
    val synced_emergency_alerts: Int,
    val synced_behavior: Int
)

interface ApiService {

    @POST("auth/register")
    suspend fun register(@Body body: RegisterRequest): TokenResponse

    @FormUrlEncoded
    @POST("auth/login")
    suspend fun login(@Field("username") u: String, @Field("password") p: String): TokenResponse

    @GET("auth/me")
    suspend fun getMe(@Header("Authorization") bearer: String): UserResponse

    @GET("contacts")
    suspend fun getContacts(@Header("Authorization") bearer: String): List<ContactResponse>

    @POST("contacts")
    suspend fun addContact(@Header("Authorization") bearer: String, @Body body: ContactRequest): ContactResponse

    @PUT("contacts/{id}")
    suspend fun updateContact(@Header("Authorization") bearer: String, @Path("id") id: Int, @Body body: ContactRequest): ContactResponse

    @PUT("contacts/selection")
    suspend fun updateContactSelection(@Header("Authorization") bearer: String, @Body body: ContactSelectionRequest): List<ContactResponse>

    @DELETE("contacts/{id}")
    suspend fun deleteContact(@Header("Authorization") bearer: String, @Path("id") id: Int)

    @GET("contacts/settings")
    suspend fun getContactSettings(@Header("Authorization") bearer: String): EmergencyContactSettingsResponse

    @PUT("contacts/settings")
    suspend fun updateContactSettings(@Header("Authorization") bearer: String, @Body body: EmergencyContactSettingsRequest): EmergencyContactSettingsResponse

    @POST("contacts/test")
    suspend fun testEmergencyContacts(@Header("Authorization") bearer: String, @Body body: ContactTestRequest = ContactTestRequest()): ContactTestResponse

    @POST("location/ping")
    suspend fun pingLocation(@Header("Authorization") bearer: String, @Body body: LocationRequest)

    @POST("risk/assess")
    suspend fun assessRisk(@Header("Authorization") bearer: String, @Body body: RiskContextRequest): RiskAssessmentResponse

    @POST("location/share/start")
    suspend fun startLocationSharing(
        @Header("Authorization") bearer: String,
        @Body body: LocationShareStartRequest
    ): LocationShareSessionResponse

    @GET("location/share/active")
    suspend fun getActiveLocationSharing(
        @Header("Authorization") bearer: String
    ): LocationShareStatusResponse

    @POST("location/share/update")
    suspend fun updateSharedLocation(
        @Header("Authorization") bearer: String,
        @Body body: LocationShareUpdateRequest
    ): LocationShareUpdateResponse

    @POST("location/share/stop")
    suspend fun stopLocationSharing(
        @Header("Authorization") bearer: String,
        @Body body: LocationShareStopRequest
    ): LocationShareStopResponse

    @POST("location/share/{sessionPublicId}/revoke")
    suspend fun revokeLocationSharingLink(
        @Header("Authorization") bearer: String,
        @Path("sessionPublicId") sessionPublicId: String
    ): LocationShareRevokeResponse

    @POST("sos/{id}/resolve")
    suspend fun resolveSos(
        @Header("Authorization") bearer: String,
        @Path("id") id: Int
    ): Map<String, Any?>

    @GET("sos/{id}/delivery-status")
    suspend fun getSosDeliveryStatus(
        @Header("Authorization") bearer: String,
        @Path("id") id: Int
    ): SOSDeliveryStatusResponse

    @POST("sos/{id}/retry-notification")
    suspend fun retrySosNotification(
        @Header("Authorization") bearer: String,
        @Path("id") id: Int
    ): SOSRetryResponse

    @POST("sos/arm")
    suspend fun armSos(@Header("Authorization") bearer: String, @Body body: SosRequest): SosResponse

    @POST("sos/cancel")
    suspend fun cancelSos(@Header("Authorization") bearer: String, @Body body: SosCancelRequest)

    @POST("sos")
    suspend fun raiseSos(@Header("Authorization") bearer: String, @Body body: SosRequest): SosResponse

    @POST("journey/start")
    suspend fun startJourney(@Header("Authorization") bearer: String, @Body body: JourneyStartRequest): JourneyResponse

    @POST("journey/ping")
    suspend fun pingJourney(@Header("Authorization") bearer: String, @Body body: JourneyPingRequest): JourneyResponse

    @POST("journey/{id}/end")
    suspend fun endJourney(@Header("Authorization") bearer: String, @Path("id") id: Int): JourneyResponse

    @POST("sync/batch")
    suspend fun syncBatch(@Header("Authorization") bearer: String, @Body body: SyncBatchRequest): SyncBatchResponse

    @POST("sync/comprehensive")
    suspend fun syncComprehensive(@Header("Authorization") bearer: String, @Body body: ComprehensiveSyncRequest): ComprehensiveSyncResponse

    @GET("riskzones")
    suspend fun getRiskZones(@Header("Authorization") bearer: String? = null): List<RiskZoneResponse>

    @POST("api/notifications/device-token")
    suspend fun registerDeviceToken(@Header("Authorization") bearer: String, @Body body: DeviceTokenRequest): DeviceTokenResponse

    @POST("devices/token")
    suspend fun registerDevice(@Header("Authorization") bearer: String, @Body body: DeviceTokenRequest): DeviceTokenResponse

    // ---- Risk History & Trend endpoints (GET /risk/history, GET /risk/trends) ----

    @GET("risk/history")
    suspend fun getRiskHistory(
        @Header("Authorization") bearer: String,
        @Query("page") page: Int = 1,
        @Query("limit") limit: Int = 20,
        @Query("journey_id") journeyId: Int? = null,
        @Query("journey_client_id") journeyClientId: String? = null,
        @Query("is_confirmed_incident") isConfirmedIncident: Boolean? = null,
        @Query("start_time") startTime: String? = null,
        @Query("end_time") endTime: String? = null
    ): com.safeher.app.data.RiskHistoryPaginatedOut

    @GET("risk/trends")
    suspend fun getRiskTrends(
        @Header("Authorization") bearer: String,
        @Query("timeframe") timeframe: String = "7d",
        @Query("journey_id") journeyId: Int? = null
    ): com.safeher.app.data.RiskTrendsOut

    // ---- Monitoring config endpoints (GET/PUT /monitoring/config) ----

    @GET("monitoring/config")
    suspend fun getMonitoringConfig(
        @Header("Authorization") bearer: String
    ): com.safeher.app.data.MonitoringConfigOut

    @PUT("monitoring/config")
    suspend fun updateMonitoringConfig(
        @Header("Authorization") bearer: String,
        @Body body: com.safeher.app.data.MonitoringConfigIn
    ): com.safeher.app.data.MonitoringConfigOut

    // ---- Privacy / Retention endpoints (DELETE /risk/history, POST /risk/retention/prune) ----

    @DELETE("risk/history")
    suspend fun deleteRiskHistory(
        @Header("Authorization") bearer: String,
        @Query("keep_confirmed_incidents") keepConfirmedIncidents: Boolean = true,
        @Query("purge_all") purgeAll: Boolean = false,
        @Query("journey_id") journeyId: Int? = null,
        @Query("before_date") beforeDate: String? = null
    ): com.safeher.app.data.HistoryDeleteOut

    @POST("risk/retention/prune")
    suspend fun pruneRetention(
        @Header("Authorization") bearer: String,
        @Query("retention_days_override") retentionDaysOverride: Int? = null
    ): com.safeher.app.data.RetentionPruneOut

    // ---- Safe Optional Personalization endpoints ----

    @GET("personalization/profile")
    suspend fun getPersonalizationProfile(
        @Header("Authorization") bearer: String
    ): PersonalizationProfileResponse

    @PUT("personalization/settings")
    suspend fun updatePersonalizationSettings(
        @Header("Authorization") bearer: String,
        @Body body: PersonalizationSettingsRequest
    ): PersonalizationProfileResponse

    @POST("personalization/reset")
    suspend fun resetPersonalizationProfile(
        @Header("Authorization") bearer: String
    ): PersonalizationResetResponse

    @POST("personalization/calibrate")
    suspend fun calibratePersonalization(
        @Header("Authorization") bearer: String
    ): PersonalizationProfileResponse
}

data class PersonalizationSettingsRequest(
    val enabled: Boolean,
    val consent_given: Boolean
)

data class PersonalizationProfileResponse(
    val enabled: Boolean,
    val consent_given: Boolean,
    val consent_timestamp: String?,
    val status: String,
    val confidence_score: Double,
    val observation_count: Int,
    val active_days: Int,
    val min_observations_required: Int,
    val min_days_required: Int,
    val baseline_summary: Map<String, Any?> = emptyMap(),
    val data_policy_notice: String,
    val data_policy_version: String
)

data class PersonalizationResetResponse(
    val message: String,
    val status: String,
    val confidence_score: Double
)