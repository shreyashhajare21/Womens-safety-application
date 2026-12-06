package com.safeher.app.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

/**
 * Persists the JWT session token in DataStore (Preferences) so the app keeps
 * its backend identity across restarts/reboots. Without this the in-memory
 * [com.safeher.app.network.Session.token] is always null on a fresh process,
 * every authenticated ping gets a 401, and the backend's /location/latest
 * (used for live-tracking) never sees the phone's fixes.
 */
private val Context.sessionDataStore by preferencesDataStore(name = "safeher_session")

object AuthTokenStore {

    private val KEY_TOKEN = stringPreferencesKey("jwt_token")

    suspend fun load(context: Context): String? =
        context.applicationContext.sessionDataStore.data.first()[KEY_TOKEN]

    suspend fun save(context: Context, token: String) {
        context.applicationContext.sessionDataStore.edit {
            it[KEY_TOKEN] = token
        }
    }

    suspend fun clear(context: Context) {
        context.applicationContext.sessionDataStore.edit {
            it.remove(KEY_TOKEN)
        }
    }
}