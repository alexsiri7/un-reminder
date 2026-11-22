package net.interstellarai.unreminder.domain

import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.domain.model.TriggerStatus
import java.time.Duration
import java.time.Instant

/**
 * How a habit climbs and falls between dedication levels. Completions promote it; a streak of
 * dismissals demotes it. Only DISMISSED counts against a habit: Later, an expired or an opened
 * reminder say nothing about whether the habit is too big.
 */
object DedicationLadder {

    const val MAX_LEVEL = 5
    const val LEVEL_COUNT = MAX_LEVEL + 1

    val LEVEL_LABELS = listOf(
        "just starting", "unblocked", "regular",
        "committed", "routine", "your practice",
    )

    /** How many of a habit's most recent triggers must all be dismissals to demote it. */
    const val DEMOTION_STREAK = 3

    sealed interface Promotion {
        /** The completion being recorded is enough on its own. */
        data object OnCompletion : Promotion

        data class AfterCompletions(val count: Int, val window: Duration) : Promotion {
            fun windowStart(now: Instant): Instant = now - window
            fun isMetBy(completionsInWindow: Int): Boolean = completionsInWindow >= count
        }
    }

    // Roughly one completion every two days at each tier, with the window doubling as the habit
    // settles: L3 and L4 ask for the same pace as L2, sustained for two weeks and then a month.
    private val promotions: List<Promotion> = listOf(
        Promotion.OnCompletion,
        Promotion.AfterCompletions(count = 3, window = Duration.ofDays(7)),
        Promotion.AfterCompletions(count = 5, window = Duration.ofDays(7)),
        Promotion.AfterCompletions(count = 10, window = Duration.ofDays(14)),
        Promotion.AfterCompletions(count = 20, window = Duration.ofDays(28)),
    )

    /** What it takes for [habit] to climb a level, or null when it cannot climb. */
    fun promotionFor(habit: HabitEntity): Promotion? =
        if (habit.autoAdjustLevel) promotions.getOrNull(habit.dedicationLevel) else null

    fun isDemotionStreak(recentStatuses: List<TriggerStatus>): Boolean =
        recentStatuses.size >= DEMOTION_STREAK && recentStatuses.all { it == TriggerStatus.DISMISSED }

    /**
     * The level [habit] falls to after a dismissal streak, or null when it stays put. Level 0 is
     * the floor: a habit is never deactivated for being dismissed.
     */
    fun demotedLevel(habit: HabitEntity): Int? =
        if (habit.active && habit.autoAdjustLevel && habit.dedicationLevel > 0) habit.dedicationLevel - 1 else null
}
