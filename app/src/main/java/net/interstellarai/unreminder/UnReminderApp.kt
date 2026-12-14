package net.interstellarai.unreminder

import android.app.Application
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.WorkManager
import net.interstellarai.unreminder.service.activity.ActivityRecognitionManager
import net.interstellarai.unreminder.service.geofence.GeofenceManager
import net.interstellarai.unreminder.service.geofence.LocationReconciler
import net.interstellarai.unreminder.service.geofence.LocationSettingsChangedReceiver
import net.interstellarai.unreminder.service.notification.NotificationHelper
import net.interstellarai.unreminder.service.sentry.applyOptions
import net.interstellarai.unreminder.service.sentry.shouldInitSentry
import net.interstellarai.unreminder.service.worker.GenerationVersionWorker
import net.interstellarai.unreminder.service.worker.TriggerHistoryUploadWorker
import net.interstellarai.unreminder.service.worker.IntegrityTokenProvider
import net.interstellarai.unreminder.worker.EveningInvitationScheduler
import net.interstellarai.unreminder.worker.RandomIntervalWorker
import net.interstellarai.unreminder.worker.TriggerWatchdogWorker
import dagger.hilt.android.HiltAndroidApp
import io.sentry.android.core.SentryAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class UnReminderApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var notificationHelper: NotificationHelper

    @Inject
    lateinit var geofenceManager: GeofenceManager

    @Inject
    lateinit var locationReconciler: LocationReconciler

    @Inject
    lateinit var activityRecognitionManager: ActivityRecognitionManager

    @Inject
    lateinit var eveningInvitationScheduler: EveningInvitationScheduler

    @Inject
    lateinit var integrityTokenProvider: IntegrityTokenProvider

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        initSentry() // must run before super.onCreate() to capture any init-phase crashes
        super.onCreate()
        notificationHelper.createNotificationChannel()
        val workManager = WorkManager.getInstance(this)
        // Bootstrap (KEEP): guarantees a first tick within MIN/MAX_DELAY_MINUTES on a
        // fresh install or first launch, instead of waiting up to a full watchdog interval.
        RandomIntervalWorker.enqueueInitial(workManager)
        // Self-heal (KEEP, 24h periodic): re-enqueues the chain if it ever falls into a
        // terminal state, and reaps stale SCHEDULED rows.
        TriggerWatchdogWorker.enqueue(this)
        // Daily (KEEP): regenerates pools left behind by a Worker generation version bump.
        GenerationVersionWorker.enqueue(this)
        // Daily (KEEP): uploads the trigger history; the Settings switch is read when it runs.
        TriggerHistoryUploadWorker.enqueue(workManager)
        // Re-register all geofences on every launch. Android clears geofences on app update,
        // force-stop, or data clear; re-registering with INITIAL_TRIGGER_ENTER gives back the
        // enter transitions, and the reconciliation that follows corrects the set for the ones
        // that never arrive.
        // The evening invitation is bootstrapped the same way as the trigger chain (KEEP).
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            geofenceManager.registerAllFromDb()
            locationReconciler.reconcile()
            activityRecognitionManager.requestTransitionUpdates()
            eveningInvitationScheduler.ensureScheduled()
            // Prepares the Play Integrity provider ahead of the first generation call.
            integrityTokenProvider.warmUp()
        }
        // Registration is also redone whenever system Location or a provider is toggled.
        LocationSettingsChangedReceiver.register(this, geofenceManager)
    }

    private fun initSentry() {
        val dsn = BuildConfig.SENTRY_DSN
        if (!shouldInitSentry(dsn)) return
        try {
            SentryAndroid.init(this) { options ->
                applyOptions(
                    options,
                    dsn = dsn,
                    isDebug = BuildConfig.DEBUG,
                    appId = BuildConfig.APPLICATION_ID,
                    versionName = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE
                )
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Sentry init failed", e)
        }
    }

    companion object {
        private const val TAG = "UnReminderApp"
    }
}
