package net.interstellarai.unreminder.service.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import net.interstellarai.unreminder.data.db.HabitDao
import net.interstellarai.unreminder.data.db.LocationDao
import net.interstellarai.unreminder.data.db.TriggerDao
import net.interstellarai.unreminder.data.db.WindowDao
import net.interstellarai.unreminder.data.repository.TriggerHistoryUploadRepository
import net.interstellarai.unreminder.di.WorkerUrl
import java.time.Clock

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

        fun enqueue(workManager: WorkManager): Unit = TODO("Schedule the daily history upload — #603")
    }

    override suspend fun doWork(): Result = TODO("Upload the trigger history — #603")
}
