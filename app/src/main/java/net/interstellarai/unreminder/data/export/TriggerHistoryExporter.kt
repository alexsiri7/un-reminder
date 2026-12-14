package net.interstellarai.unreminder.data.export

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import net.interstellarai.unreminder.data.db.HabitDao
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.LocationDao
import net.interstellarai.unreminder.data.db.TriggerDao
import net.interstellarai.unreminder.data.db.TriggerEntity
import net.interstellarai.unreminder.data.db.WindowDao
import net.interstellarai.unreminder.data.db.WindowEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Writes every recorded trigger, with the current habits and windows, to one JSON file and
 * returns the share-sheet intent carrying it. Each trigger carries its habit, times, outcome,
 * origin, place, activity mode, dedication level, text and style. Places go out by name, never
 * as coordinates (trigger-history spec, "The full history can be exported").
 */
@Singleton
class TriggerHistoryExporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val triggerDao: TriggerDao,
    private val habitDao: HabitDao,
    private val windowDao: WindowDao,
    private val locationDao: LocationDao,
) {
    suspend fun export(): Intent = withContext(Dispatchers.IO) { share(buildJson().toString(2)) }

    private suspend fun buildJson(): JSONObject {
        val habits = habitDao.getAll().first()
        val habitNames = habits.associate { it.id to it.name }
        val locationNames = locationDao.getAllList().associate { it.id to it.name }
        val zone = ZoneId.systemDefault()
        return JSONObject()
            .put("exportedAt", Instant.now().format(zone))
            .put("timeZone", zone.id)
            .put("triggers", JSONArray(triggerDao.getAllRecorded().map { it.toJson(habitNames, locationNames, zone) }))
            .put("habits", JSONArray(habits.map { it.toJson() }))
            .put("windows", JSONArray(windowDao.getAll().first().map { it.toJson() }))
    }

    private fun share(json: String): Intent {
        val dir = File(context.cacheDir, EXPORT_DIR).apply { mkdirs() }
        // Only the latest export is kept: an older one would otherwise linger in the cache.
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "unreminder-history-${LocalDate.now()}.json").apply { writeText(json) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/json")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // The read grant reaches the chosen app through the chooser only via clipData.
        send.clipData = ClipData.newRawUri(null, uri)
        return Intent.createChooser(send, "Export history")
    }

    private companion object {
        /** Must match the cache-path in res/xml/file_paths.xml. */
        const val EXPORT_DIR = "exports"
    }
}

private fun TriggerEntity.toJson(
    habitNames: Map<Long, String>,
    locationNames: Map<Long, String>,
    zone: ZoneId,
): JSONObject = JSONObject()
    .putOrNull("habit", habitId?.let(habitNames::get))
    .put("scheduledAt", scheduledAt.format(zone))
    .putOrNull("firedAt", firedAt?.format(zone))
    .put("outcome", status.name)
    .putOrNull("outcomeAt", outcomeAt?.format(zone))
    .putOrNull("origin", origin(source))
    .putOrNull("location", locationId?.let(locationNames::get))
    .putOrNull("activityMode", activityMode?.name)
    .putOrNull("dedicationLevel", dedicationLevel)
    .putOrNull("text", generatedPrompt)
    .putOrNull("style", style?.name)

/**
 * What started the trigger. README §5 names two kinds, a time-window check and an arrival;
 * `random_interval` is the window check. Every other source (a pull surface, a removed manual
 * trigger) goes out as recorded, and an unrecorded one as null.
 */
private fun origin(source: String?): String? = when (source) {
    "random_interval" -> "timeWindow"
    else -> source
}

private fun HabitEntity.toJson(): JSONObject = JSONObject()
    .put("name", name)
    .put("dedicationLevel", dedicationLevel)
    .put("active", active)
    .put("dailyLimit", dailyLimit)
    .put("cooldownMinutes", cooldownMinutes)

private fun WindowEntity.toJson(): JSONObject = JSONObject()
    .put("name", name)
    .put("start", startTime.toString())
    .put("end", endTime.toString())
    .put("days", JSONArray(DayOfWeek.entries.filter { daysOfWeekBitmask and (1 shl (it.value - 1)) != 0 }.map { it.name }))
    .put("active", active)

private fun Instant.format(zone: ZoneId): String = atZone(zone).toOffsetDateTime().toString()

/** JSONObject.put drops the key for a Kotlin null; an export keeps it, as JSON null. */
private fun JSONObject.putOrNull(key: String, value: Any?): JSONObject = put(key, value ?: JSONObject.NULL)
