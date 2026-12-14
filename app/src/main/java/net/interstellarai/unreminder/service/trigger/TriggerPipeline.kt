package net.interstellarai.unreminder.service.trigger

import android.util.Log
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.repository.HabitLevelDescriptionRepository
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.data.repository.TriggerRepository
import net.interstellarai.unreminder.data.repository.VariationRepository
import net.interstellarai.unreminder.domain.model.ActivityMode
import net.interstellarai.unreminder.domain.model.ActivityState
import net.interstellarai.unreminder.domain.model.NotificationStyle
import net.interstellarai.unreminder.domain.model.NotificationVariant
import net.interstellarai.unreminder.domain.model.TriggerStatus
import net.interstellarai.unreminder.domain.model.VariantTreatment
import net.interstellarai.unreminder.service.activity.ActivityRecognitionManager
import net.interstellarai.unreminder.service.geofence.GeofenceManager
import net.interstellarai.unreminder.service.geofence.LocationReconciler
import net.interstellarai.unreminder.service.notification.NotificationHelper
import net.interstellarai.unreminder.service.worker.RefillScheduler
import net.interstellarai.unreminder.widget.WidgetRefresher
import io.sentry.Breadcrumb
import io.sentry.Sentry
import io.sentry.SentryLevel
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

@Singleton
class TriggerPipeline @Inject constructor(
    private val habitRepository: HabitRepository,
    private val triggerRepository: TriggerRepository,
    private val geofenceManager: GeofenceManager,
    private val locationReconciler: LocationReconciler,
    private val activityRecognitionManager: ActivityRecognitionManager,
    private val notificationHelper: NotificationHelper,
    private val variationRepository: VariationRepository,
    private val refillScheduler: RefillScheduler,
    private val levelDescriptionRepository: HabitLevelDescriptionRepository,
    private val widgetRefresher: WidgetRefresher,
) {
    companion object {
        private const val TAG = "TriggerPipeline"
        internal const val CAP_MINUTES = 1440L
        internal const val MINUTES_PER_WEIGHT_UNIT = 120L // weight increases by 1 per 2 hours
        internal val MAX_WEIGHT = 1.0 + CAP_MINUTES / MINUTES_PER_WEIGHT_UNIT.toDouble()

        internal fun computeWeight(lastFiredMillis: Long?, nowMillis: Long): Double {
            lastFiredMillis ?: return MAX_WEIGHT
            val minutesSince = maxOf(0L, (nowMillis - lastFiredMillis) / 60_000L)
            return 1.0 + minOf(minutesSince, CAP_MINUTES) / MINUTES_PER_WEIGHT_UNIT.toDouble()
        }

        internal fun pickWeighted(
            habits: List<HabitEntity>,
            lastFiredMillisById: Map<Long, Long?>,
            nowMillis: Long
        ): HabitEntity {
            val weights = habits.map { computeWeight(lastFiredMillisById[it.id], nowMillis) }
            val total = weights.sum()
            var r = Random.nextDouble() * total
            for ((habit, weight) in habits.zip(weights)) {
                r -= weight
                if (r <= 0.0) return habit
            }
            return habits.last() // floating-point safety: loop always exits above for positive weights
        }
    }

    suspend fun execute(triggerId: Long) {
        val trigger = triggerRepository.getById(triggerId) ?: run {
            Log.w(TAG, "Trigger $triggerId not found, skipping")
            return
        }
        if (trigger.status != TriggerStatus.SCHEDULED) return

        // Correct the location set before it decides which habits are eligible, so a missed
        // geofence transition cannot suppress or mis-target this notification.
        locationReconciler.reconcile()
        val locationIds = geofenceManager.currentLocationIds.value

        try {
            val mode = when (val state = activityRecognitionManager.resolve().state) {
                // A DISMISSED written here never reaches DismissalTracker, so no habit pays for it.
                ActivityState.Cycling -> {
                    Log.d(TAG, "Cycling, suppressing trigger $triggerId")
                    triggerRepository.updateOutcome(triggerId, TriggerStatus.DISMISSED)
                    return
                }
                is ActivityState.Mode -> state.mode
            }

            val eligibleHabits = habitRepository.getEligibleHabits(locationIds, mode)
            if (eligibleHabits.isEmpty()) {
                Log.d(TAG, "No eligible habits for locationIds=$locationIds mode=$mode, skipping trigger $triggerId")
                triggerRepository.updateOutcome(triggerId, TriggerStatus.DISMISSED)
                return
            }

            val nowMillis = System.currentTimeMillis()
            val lastFiredMap = eligibleHabits.associate { h ->
                h.id to triggerRepository.getLastFiredForHabit(h.id)
            }
            val habit = pickWeighted(eligibleHabits, lastFiredMap, nowMillis)
            val resolvedPrompt = resolvePrompt(habit, mode)

            // Read while this trigger is still SCHEDULED: FIRED is written nowhere but
            // updateFired below, so the list means exactly "posted, no outcome yet" and
            // cannot contain the notification this run is about to post.
            val outstandingIds = triggerRepository.getFiredIds()

            // The look is the variant's (#416), derived from its id so every surface agrees,
            // and frozen with the fired row so a style can still be read against its outcome.
            // The sprite tag is frozen alongside so the detail screen can show the same mascot
            // the notification carried.
            val seed = VariantTreatment.seed(resolvedPrompt.variationId, habit.id)
            val style = NotificationStyle.forSeed(seed)

            triggerRepository.updateFired(
                id = triggerId,
                habitId = habit.id,
                prompt = resolvedPrompt.text,
                actionUrl = resolvedPrompt.actionUrl,
                style = style,
                spriteTag = resolvedPrompt.spriteTag,
                variationId = resolvedPrompt.variationId,
                activityMode = mode,
                dedicationLevel = habit.dedicationLevel,
                locationId = firedAtLocation(habit, locationIds),
            )

            notificationHelper.postTriggerNotification(
                triggerId = triggerId,
                promptText = resolvedPrompt.text,
                habitName = habit.name,
                style = style,
                treatmentSeed = seed,
                actionUrl = resolvedPrompt.actionUrl,
                spriteTag = resolvedPrompt.spriteTag,
            )
            // Destructive, so it waits until the replacement is actually up: a post that
            // throws must leave the standing notification there to be answered.
            expireOutstandingNotifications(outstandingIds)
            widgetRefresher.refresh()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Trigger pipeline failed for trigger=$triggerId", e)
            Sentry.captureException(e) { scope ->
                scope.setTag("component", "trigger-pipeline")
                scope.setTag("trigger_id", triggerId.toString())
            }
            triggerRepository.updateOutcome(triggerId, TriggerStatus.DISMISSED)
        }
    }

    /**
     * The saved place this nudge fired at: one the habit is tied to when it has any, else any
     * place the user is at. Smallest id, so a stay at overlapping places records one stably.
     */
    private suspend fun firedAtLocation(habit: HabitEntity, locationIds: Set<Long>): Long? {
        if (locationIds.isEmpty()) return null
        val habitPlaces = habitRepository.getLocationIds(habit.id)
        val candidates = if (habitPlaces.isEmpty()) locationIds else locationIds intersect habitPlaces.toSet()
        return candidates.minOrNull()
    }

    /** Only one unanswered nudge may stand at a time (#369). */
    private suspend fun expireOutstandingNotifications(outstandingIds: List<Long>) {
        for (outstandingId in outstandingIds) {
            try {
                // Cancelled before the outcome is written: a tap that slips through in
                // between still reads FIRED and records the real outcome, which the
                // guarded write then declines to overwrite.
                notificationHelper.cancelNotification(outstandingId)
                triggerRepository.expireIfUnanswered(outstandingId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "expiring superseded trigger=$outstandingId failed — non-fatal, continuing", e)
            }
        }
    }

    private suspend fun resolvePrompt(habit: HabitEntity, mode: ActivityMode): NotificationVariant =
        pooledVariant(habit, mode) ?: fallbackVariant(habit)

    private suspend fun pooledVariant(habit: HabitEntity, mode: ActivityMode): NotificationVariant? {
        val variation = try {
            variationRepository.pickRandomUnused(habit.id, mode)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "variationRepository.pickRandomUnused failed — falling back to habit.name", e)
            // The pool-empty fallback below is indistinguishable from this failure without a report.
            Sentry.captureException(e) { scope ->
                scope.setTag("component", "trigger-pipeline")
                scope.setTag("stage", "pick-variation")
                scope.setExtra("habit_id", habit.id.toString())
            }
            null
        } ?: return null

        try {
            if (variationRepository.needsRefill(habit.id)) {
                refillScheduler.enqueueForHabit(habit.id)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "needsRefill/enqueue failed — non-fatal, continuing", e)
        }
        return NotificationVariant(
            text = variation.text,
            actionUrl = variation.actionUrl,
            spriteTag = variation.spriteTag,
            variationId = variation.id,
        )
    }

    private suspend fun fallbackVariant(habit: HabitEntity): NotificationVariant {
        Log.w(TAG, "pool empty for habit ${habit.id} — falling back to level description")
        // The habit id stays out of the message: Sentry fingerprints on it, so an
        // interpolated id opens one issue per habit.
        Sentry.addBreadcrumb(Breadcrumb().apply {
            category = "trigger"
            message = "Variation pool empty"
            level = SentryLevel.INFO
            setData("habit_id", habit.id.toString())
        })
        try {
            refillScheduler.enqueueForHabit(habit.id)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "refill enqueue failed for habit=${habit.id} — non-fatal", e)
        }
        val levelDesc = try {
            levelDescriptionRepository.getDescriptionForLevel(habit.id, habit.dedicationLevel)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "level description fetch failed for habit=${habit.id} — non-fatal", e)
            null
        }
        val text = levelDesc?.takeIf { it.isNotBlank() } ?: habit.name
        return NotificationVariant(text = text, actionUrl = null)
    }
}
