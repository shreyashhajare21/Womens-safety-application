package com.safeher.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.contactSettingsDataStore by preferencesDataStore(name = "safeher_contact_settings")

data class LocalContactSettings(
    val emergencyCallingEnabled: Boolean = false,
    val callPriorityOnly: Boolean = true,
    val callConfirmationRequired: Boolean = true,
    val locationSharingEnabled: Boolean = true,
    val locationSharingMode: String = "EMERGENCY_ONLY", // EMERGENCY_ONLY | ACTIVE_JOURNEY | LIVE_CONTINUOUS
    val includeLiveTrackingLink: Boolean = true,
    val consentAccepted: Boolean = false,
    val consentTimestamp: String? = null,
    val privacyPolicyVersion: String = "1.0.0"
)

/**
 * Offline-first persistence for emergency calling, location sharing, and user privacy consent.
 */
object ContactSettingsStore {
    private val KEY_CALLING = booleanPreferencesKey("emergency_calling_enabled")
    private val KEY_CALL_PRIORITY_ONLY = booleanPreferencesKey("call_priority_only")
    private val KEY_CALL_CONFIRM = booleanPreferencesKey("call_confirmation_required")
    private val KEY_LOC_SHARING = booleanPreferencesKey("location_sharing_enabled")
    private val KEY_LOC_MODE = stringPreferencesKey("location_sharing_mode")
    private val KEY_LOC_LINK = booleanPreferencesKey("include_live_tracking_link")
    private val KEY_CONSENT = booleanPreferencesKey("consent_accepted")
    private val KEY_CONSENT_TS = stringPreferencesKey("consent_timestamp")
    private val KEY_POLICY_VER = stringPreferencesKey("privacy_policy_version")

    fun observe(context: Context): Flow<LocalContactSettings> =
        context.applicationContext.contactSettingsDataStore.data.map { prefs ->
            LocalContactSettings(
                emergencyCallingEnabled = prefs[KEY_CALLING] ?: false,
                callPriorityOnly = prefs[KEY_CALL_PRIORITY_ONLY] ?: true,
                callConfirmationRequired = prefs[KEY_CALL_CONFIRM] ?: true,
                locationSharingEnabled = prefs[KEY_LOC_SHARING] ?: true,
                locationSharingMode = prefs[KEY_LOC_MODE] ?: "EMERGENCY_ONLY",
                includeLiveTrackingLink = prefs[KEY_LOC_LINK] ?: true,
                consentAccepted = prefs[KEY_CONSENT] ?: false,
                consentTimestamp = prefs[KEY_CONSENT_TS],
                privacyPolicyVersion = prefs[KEY_POLICY_VER] ?: "1.0.0"
            )
        }

    suspend fun load(context: Context): LocalContactSettings = observe(context).first()

    suspend fun save(context: Context, settings: LocalContactSettings) {
        context.applicationContext.contactSettingsDataStore.edit { prefs ->
            prefs[KEY_CALLING] = settings.emergencyCallingEnabled
            prefs[KEY_CALL_PRIORITY_ONLY] = settings.callPriorityOnly
            prefs[KEY_CALL_CONFIRM] = settings.callConfirmationRequired
            prefs[KEY_LOC_SHARING] = settings.locationSharingEnabled
            prefs[KEY_LOC_MODE] = settings.locationSharingMode
            prefs[KEY_LOC_LINK] = settings.includeLiveTrackingLink
            prefs[KEY_CONSENT] = settings.consentAccepted
            if (settings.consentTimestamp != null) {
                prefs[KEY_CONSENT_TS] = settings.consentTimestamp
            } else {
                prefs.remove(KEY_CONSENT_TS)
            }
            prefs[KEY_POLICY_VER] = settings.privacyPolicyVersion
        }
    }
}
