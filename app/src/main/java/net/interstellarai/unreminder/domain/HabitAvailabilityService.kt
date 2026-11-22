package net.interstellarai.unreminder.domain

import android.util.Log
import io.sentry.Breadcrumb
import io.sentry.Sentry
import io.sentry.SentryLevel
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.data.repository.TriggerRepository
import net.interstellarai.unreminder.data.repository.WindowRepository
import net.interstellarai.unreminder.domain.model.TriggerStatus
import net.interstellarai.unreminder.service.activity.ActivityRecognitionManager
import net.interstellarai.unreminder.service.geofence.GeofenceManager
import java.time.Clock
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether a notification may fire for a habit with this status. This is the trigger gate and
 * stays strict; what the Now menu and widget offer is decided by [DisplayTier] instead.
 */
val AvailabilityStatus.isDoableNow: Boolean
    get() = when (this) {
        is AvailabilityStatus.Available, is AvailabilityStatus.NewHabit -> true
        is AvailabilityStatus.Unavailable -> false
    }

/**
 * Where a habit sits on the Now menu and the widget, best first. Availability decides whether
 * to interrupt the user; once they have come looking there is nothing to protect them from, so
 * an unavailable habit is ranked lower rather than hidden. The last five values are the blocked
 * tier, ordered by how actionable the block is: pacing the user set themselves, then the wrong
 * activity (changed by sitting down, and the least certain reading of the lot), then the wrong
 * time, then the wrong place, then already done today.
 */
enum class DisplayTier { DOABLE, RECENTLY_DISMISSED, PACED, WRONG_ACTIVITY, OUT_OF_HOURS, ELSEWHERE, DONE_TODAY }

@Singleton
class HabitAvailabilityService @Inject constructor(
    private val habitRepository: HabitRepository,
    private val windowRepository: WindowRepository,
    private val triggerRepository: TriggerRepository,
    private val geofenceManager: GeofenceManager,
    private val activityRecognitionManager: ActivityRecognitionManager,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "HabitAvailabilityService"

        // Availability is recomputed on every menu render and widget refresh; recording
        // each location denial would push everything else out of the breadcrumb ring.
        private const val LOCATION_DENIAL_SAMPLE_EVERY = 20L
    }

    private val locationDenials = AtomicLong()

    /**
     * Computes the current availability status for an existing habit, checking each
     * ineligibility reason independently (see [HabitEligibility]).
     *
     * The service fetches its own locationIds and windowIds for the given habit.
     */
    suspend fun computeAvailability(habit: HabitEntity): AvailabilityStatus {
        val locationIds = habitRepository.getLocationIds(habit.id).toSet()
        val windowIds = habitRepository.getWindowIds(habit.id).toSet()
        return computeAvailability(habit, locationIds, windowIds)
    }

    /**
     * Computes availability for a list of habits in one pass, returning a map from
     * habit id to availability status.
     */
    suspend fun computeForAll(habits: List<HabitEntity>): Map<Long, AvailabilityStatus> {
        return habits.associate { habit ->
            habit.id to try {
                computeAvailability(habit)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "computeForAll: availability computation failed for habit ${habit.id}", e)
                AvailabilityStatus.Available
            }
        }
    }

    /**
     * The display tier of every active habit, keyed by id. Paused habits get no entry: switching
     * a habit off is the user's decision, not a contextual block, so it is never surfaced.
     *
     * A habit whose most recent trigger went unanswered — dismissed outright, or expired when a
     * later nudge superseded it — ranks as [DisplayTier.RECENTLY_DISMISSED] whatever else blocks
     * it; passing on it is the more telling reason. A trigger answered with Later is not
     * unanswered: the habit ranks by its ordinary blockers, so Later confers no placement (#370).
     * A habit blocked for several reasons takes the least actionable of them.
     */
    suspend fun computeDisplayTiers(habits: List<HabitEntity>): Map<Long, DisplayTier> {
        val availability = computeForAll(habits)
        return buildMap {
            for (habit in habits) {
                val blockedBy = (availability.getValue(habit.id) as? AvailabilityStatus.Unavailable)?.reasons.orEmpty()
                if (UnavailableReason.INACTIVE in blockedBy) continue
                put(
                    habit.id,
                    if (lastTriggerWentUnanswered(habit.id)) DisplayTier.RECENTLY_DISMISSED
                    else blockedBy.maxOfOrNull { blockedTier(it) } ?: DisplayTier.DOABLE,
                )
            }
        }
    }

    private suspend fun lastTriggerWentUnanswered(habitId: Long): Boolean {
        val status = triggerRepository.getLastNForHabit(habitId, 1).firstOrNull()?.status
        return status == TriggerStatus.DISMISSED || status == TriggerStatus.EXPIRED
    }

    private fun blockedTier(reason: UnavailableReason): DisplayTier = when (reason) {
        UnavailableReason.COOLDOWN, UnavailableReason.DAILY_LIMIT -> DisplayTier.PACED
        UnavailableReason.ACTIVITY_MODE -> DisplayTier.WRONG_ACTIVITY
        UnavailableReason.TIME_WINDOW -> DisplayTier.OUT_OF_HOURS
        UnavailableReason.LOCATION -> DisplayTier.ELSEWHERE
        UnavailableReason.COMPLETED -> DisplayTier.DONE_TODAY
        UnavailableReason.INACTIVE -> throw IllegalArgumentException("paused habits are never ranked for display")
    }

    /**
     * Internal implementation — accepts pre-fetched ids to avoid redundant DB calls
     * when the caller already has them (e.g. HabitEditViewModel which loaded them for
     * the reactive recompute path).
     */
    internal suspend fun computeAvailability(
        habit: HabitEntity,
        locationIds: Set<Long>,
        windowIds: Set<Long>,
    ): AvailabilityStatus {
        val now = ZonedDateTime.now(clock)
        val startOfDayMillis = DayBoundaries.of(now).startOfDayMillis
        val facts = EligibilityFacts(
            requiredLocationIds = locationIds,
            currentLocationIds = if (locationIds.isEmpty()) emptySet() else geofenceManager.currentLocationIds.value,
            windowIds = windowIds,
            activeWindows = if (windowIds.isEmpty()) emptyList() else windowRepository.getActiveWindows(),
            activityState = if (habit.supportedModes.isEmpty()) null else activityRecognitionManager.resolve().state,
            lastFiredOrDismissedMillis =
                if (habit.cooldownMinutes > 0) triggerRepository.getLastFiredOrDismissedForHabit(habit.id) else null,
            completedTodayCount = triggerRepository.countCompletedSince(habit.id, startOfDayMillis),
            dailyCompletionCount = triggerRepository.countDailyCompletionsSince(habit.id, startOfDayMillis),
        )
        val status = HabitEligibility.evaluate(habit, facts, now)
        if (status is AvailabilityStatus.Unavailable && UnavailableReason.LOCATION in status.reasons) {
            recordLocationDenial(habit.id, facts.currentLocationIds)
        }
        return status
    }

    private fun recordLocationDenial(habitId: Long, currentIds: Set<Long>) {
        if (locationDenials.getAndIncrement() % LOCATION_DENIAL_SAMPLE_EVERY != 0L) return
        Sentry.addBreadcrumb(Breadcrumb().apply {
            category = "geofence"
            message = "Habit unavailable: not at a required location"
            level = SentryLevel.INFO
            setData("habit_id", habitId.toString())
            setData("current_ids", currentIds.sorted().toString())
        })
    }
}
