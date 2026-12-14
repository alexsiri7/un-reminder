package net.interstellarai.unreminder.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import javax.inject.Inject
import javax.inject.Singleton

/** The Settings switch for the daily history upload, on by default, and where the upload left off. */
@Singleton
class TriggerHistoryUploadRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>
) {
    suspend fun setEnabled(enabled: Boolean): Unit = TODO("Store the history upload switch — #603")
}
