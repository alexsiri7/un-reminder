package net.interstellarai.unreminder.data.export

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import net.interstellarai.unreminder.data.db.HabitDao
import net.interstellarai.unreminder.data.db.LocationDao
import net.interstellarai.unreminder.data.db.TriggerDao
import net.interstellarai.unreminder.data.db.WindowDao
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Writes every recorded trigger, with the current habits and windows, to one JSON file and
 * returns the share-sheet intent carrying it. Places go out by name, never as coordinates
 * (trigger-history spec, "The full history can be exported").
 */
@Singleton
class TriggerHistoryExporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val triggerDao: TriggerDao,
    private val habitDao: HabitDao,
    private val windowDao: WindowDao,
    private val locationDao: LocationDao,
) {
    suspend fun export(): Intent = TODO("Export the trigger history — #593")
}
