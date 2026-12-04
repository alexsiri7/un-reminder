package net.interstellarai.unreminder.service.trigger

import android.util.Log
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.data.repository.TriggerRepository
import net.interstellarai.unreminder.domain.DedicationLadder
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/** Applies [DedicationLadder] to a habit when one of its triggers is dismissed or completed. */
@Singleton
class DismissalTracker @Inject constructor(
    private val triggerRepository: TriggerRepository,
    private val habitRepository: HabitRepository,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "DismissalTracker"
    }

    suspend fun onDismissed(triggerId: Long) {
        val trigger = triggerRepository.getById(triggerId) ?: run {
            Log.w(TAG, "Trigger $triggerId not found, skipping dismissal check")
            return
        }
        val habitId = trigger.habitId ?: run {
            Log.d(TAG, "Trigger $triggerId has no habitId, skipping dismissal check")
            return
        }

        val recent = triggerRepository.getLastNForHabit(habitId, DedicationLadder.DEMOTION_STREAK)
        if (!DedicationLadder.isDemotionStreak(recent.map { it.status })) {
            Log.d(TAG, "Habit $habitId has no dismissal streak, skipping")
            return
        }

        val habit = habitRepository.getByIdOnce(habitId) ?: run {
            Log.w(TAG, "Habit $habitId not found, cannot demote")
            return
        }
        val newLevel = DedicationLadder.demotedLevel(habit) ?: run {
            Log.d(TAG, "Habit ${habit.name} stays at level ${habit.dedicationLevel} (active=${habit.active}, autoAdjustLevel=${habit.autoAdjustLevel})")
            return
        }
        Log.i(TAG, "Habit ${habit.name} demoted to level $newLevel")
        habitRepository.update(habit.copy(dedicationLevel = newLevel))
    }

    suspend fun onCompleted(triggerId: Long) {
        val trigger = triggerRepository.getById(triggerId) ?: run {
            Log.w(TAG, "Trigger $triggerId not found, skipping completion check")
            return
        }
        val habitId = trigger.habitId ?: run {
            Log.d(TAG, "Trigger $triggerId has no habitId, skipping completion check")
            return
        }
        val habit = habitRepository.getByIdOnce(habitId) ?: run {
            Log.w(TAG, "Habit $habitId not found, cannot promote")
            return
        }
        val promotion = DedicationLadder.promotionFor(habit) ?: run {
            Log.d(TAG, "Habit ${habit.name} cannot climb from level ${habit.dedicationLevel} (autoAdjustLevel=${habit.autoAdjustLevel}), skipping promotion")
            return
        }

        val promotes = when (promotion) {
            DedicationLadder.Promotion.OnCompletion -> true
            is DedicationLadder.Promotion.AfterCompletions -> {
                val since = promotion.windowStart(clock.instant()).toEpochMilli()
                promotion.isMetBy(triggerRepository.getCompletionsSince(habitId, since).size)
            }
        }
        if (promotes) {
            habitRepository.update(habit.copy(dedicationLevel = habit.dedicationLevel + 1))
            Log.i(TAG, "Habit ${habit.name} promoted to level ${habit.dedicationLevel + 1}")
        }
    }
}
