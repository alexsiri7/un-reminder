package net.interstellarai.unreminder.data.repository

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/** The Settings switch for the daily history upload, on by default, and where the upload left off. */
@Singleton
class TriggerHistoryUploadRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>
) {
    private val enabledKey = booleanPreferencesKey("history_upload_enabled")
    private val lastUploadedAtKey = longPreferencesKey("history_upload_last_uploaded_at")
    private val changedSinceKey = longPreferencesKey("history_upload_changed_since")
    private val cursorTokenKey = stringPreferencesKey("history_upload_cursor_token")

    private val prefs: Flow<Preferences> = dataStore.data
        .catch { e ->
            if (e is IOException) {
                Log.w(TAG, "DataStore read error, defaulting history upload settings", e)
                emit(emptyPreferences())
            } else {
                throw e
            }
        }

    val enabled: Flow<Boolean> = prefs.map { it[enabledKey] ?: true }

    /** When the last upload succeeded, or null if none has. */
    val lastUploadedAt: Flow<Instant?> = prefs.map { p -> p[lastUploadedAtKey]?.let(Instant::ofEpochMilli) }

    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { p -> p[enabledKey] = enabled }
    }

    /**
     * Triggers changed at or after this instant are still to upload under [token]; null until an
     * upload under it succeeds. The Worker stores history per token, so a new token starts over.
     */
    suspend fun changedSince(token: String): Instant? {
        val p = prefs.first()
        return if (p[cursorTokenKey] == token) p[changedSinceKey]?.let(Instant::ofEpochMilli) else null
    }

    suspend fun markUploaded(token: String, at: Instant, changedSince: Instant) {
        dataStore.edit { p ->
            p[lastUploadedAtKey] = at.toEpochMilli()
            p[changedSinceKey] = changedSince.toEpochMilli()
            p[cursorTokenKey] = token
        }
    }

    private companion object {
        const val TAG = "TriggerHistoryUploadRepository"
    }
}
