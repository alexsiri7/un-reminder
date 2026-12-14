package net.interstellarai.unreminder.service.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.sentry.Sentry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import net.interstellarai.unreminder.data.db.HabitDao
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.LocationDao
import net.interstellarai.unreminder.data.db.TriggerDao
import net.interstellarai.unreminder.data.db.TriggerEntity
import net.interstellarai.unreminder.data.db.WindowDao
import net.interstellarai.unreminder.data.db.WindowEntity
import net.interstellarai.unreminder.data.repository.TriggerHistoryUploadRepository
import net.interstellarai.unreminder.di.WorkerUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Clock
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Daily upload of every trigger recorded or changed since the last successful upload, with every
 * habit and window, to the Worker. Places go out by name, never as coordinates (trigger-history
 * spec, "The history uploads itself every day").
 */
@HiltWorker
class TriggerHistoryUploadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    @WorkerUrl private val workerUrl: String,
    private val workerRegistrar: WorkerRegistrar,
    private val requestyProxyClient: RequestyProxyClient,
    private val uploadRepository: TriggerHistoryUploadRepository,
    private val triggerDao: TriggerDao,
    private val habitDao: HabitDao,
    private val windowDao: WindowDao,
    private val locationDao: LocationDao,
    private val clock: Clock,
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        const val WORK_NAME = "trigger_history_upload"
        const val INTERVAL_HOURS = 24L
        private const val TAG = "TriggerHistoryUpload"

        /**
         * A trigger whose fired_at or outcome_at was read from the clock just before an upload
         * started can commit just after that upload read the table; the next upload reaches back
         * this far to catch it. The Worker keys triggers by id, so a re-sent one only overwrites.
         */
        private val OVERLAP: Duration = Duration.ofMinutes(1)

        // KEEP preserves an already-scheduled interval; switch to UPDATE if INTERVAL_HOURS changes.
        fun enqueue(workManager: WorkManager) {
            val request = PeriodicWorkRequestBuilder<TriggerHistoryUploadWorker>(INTERVAL_HOURS, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            workManager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    override suspend fun doWork(): Result {
        if (!uploadRepository.enabled.first() || workerUrl.isBlank()) return Result.success()
        // Registration failed and recorded why; the cursor stays put until a token exists.
        val token = workerRegistrar.ensureToken()
        if (token.isBlank()) return Result.retry()

        val startedAt = clock.instant()
        return try {
            requestyProxyClient.uploadHistory(history(uploadRepository.changedSince(token)), workerUrl, token)
            uploadRepository.markUploaded(token, at = clock.instant(), changedSince = startedAt.minus(OVERLAP))
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Worker unreachable, will retry", e)
            Result.retry()
        } catch (e: WorkerAuthException) {
            if (workerRegistrar.discardRejected(token)) {
                Result.retry()
            } else {
                Log.w(TAG, "Token rejected", e)
                Result.failure()
            }
        } catch (e: WorkerError) {
            if (e.isServerError()) {
                Log.w(TAG, "Server error ${e.code}, will retry", e)
                Result.retry()
            } else {
                reportUnexpected(e)
            }
        } catch (e: Exception) {
            reportUnexpected(e)
        }
    }

    /** Every trigger changed at or after [changedSince] (all of them when null), with every habit and window. */
    private suspend fun history(changedSince: Instant?): JSONObject {
        val triggers = changedSince?.let { triggerDao.getRecordedChangedSince(it.toEpochMilli()) } ?: triggerDao.getAllRecorded()
        val habits = habitDao.getAll().first()
        val habitNames = habits.associate { it.id to it.name }
        val locationNames = locationDao.getAllList().associate { it.id to it.name }
        val zone = clock.zone
        return JSONObject()
            .put("triggers", JSONArray(triggers.map { it.toJson(habitNames, locationNames, zone) }))
            .put("habits", JSONArray(habits.map { it.toJson() }))
            .put("windows", JSONArray(windowDao.getAll().first().map { it.toJson() }))
    }

    private fun reportUnexpected(e: Exception): Result {
        Log.e(TAG, "History upload failed", e)
        Sentry.captureException(e) { scope -> scope.setTag("component", "history-upload-worker") }
        return Result.failure()
    }
}

private fun TriggerEntity.toJson(
    habitNames: Map<Long, String>,
    locationNames: Map<Long, String>,
    zone: ZoneId,
): JSONObject = JSONObject()
    .put("id", id)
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

/** JSONObject.put drops the key for a Kotlin null; an upload keeps it, as JSON null. */
private fun JSONObject.putOrNull(key: String, value: Any?): JSONObject = put(key, value ?: JSONObject.NULL)
