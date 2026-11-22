package net.interstellarai.unreminder.domain

import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.WindowEntity
import net.interstellarai.unreminder.domain.model.ActivityState
import java.time.ZonedDateTime

sealed class AvailabilityStatus {
    object Available : AvailabilityStatus()
    object NewHabit : AvailabilityStatus()
    data class Unavailable(val reasons: List<UnavailableReason>) : AvailabilityStatus()
}

enum class UnavailableReason { INACTIVE, LOCATION, TIME_WINDOW, ACTIVITY_MODE, COMPLETED, COOLDOWN, DAILY_LIMIT }

/**
 * The calendar readings of one instant that eligibility is decided by, in that instant's zone.
 * HabitDao.getEligibleHabits takes these same values as query parameters, so the SQL gate and
 * [HabitEligibility] read the day the same way.
 */
data class DayBoundaries(val startOfDayMillis: Long, val secondOfDay: Int, val dayOfWeekBit: Int) {
    companion object {
        fun of(now: ZonedDateTime) = DayBoundaries(
            startOfDayMillis = now.toLocalDate().atStartOfDay(now.zone).toInstant().toEpochMilli(),
            secondOfDay = now.toLocalTime().toSecondOfDay(),
            dayOfWeekBit = 1 shl (now.dayOfWeek.value - 1),
        )
    }
}

/**
 * Everything about the world the eligibility rules read, already fetched. A fact no rule of the
 * habit consults may be left at its default, so a caller can skip lookups that cannot change the
 * answer: [activityState] is only read for a habit with supported modes, for instance.
 */
data class EligibilityFacts(
    val requiredLocationIds: Set<Long> = emptySet(),
    val currentLocationIds: Set<Long> = emptySet(),
    val windowIds: Set<Long> = emptySet(),
    val activeWindows: List<WindowEntity> = emptyList(),
    val activityState: ActivityState? = null,
    val lastFiredOrDismissedMillis: Long? = null,
    val completedTodayCount: Int = 0,
    val dailyCompletionCount: Int = 0,
)

/**
 * Whether a habit may be offered right now, and every reason it may not. Each reason mirrors a
 * clause of the SQL in HabitDao.getEligibleHabits, which applies the same rules as one query.
 */
object HabitEligibility {

    fun evaluate(habit: HabitEntity, facts: EligibilityFacts, now: ZonedDateTime): AvailabilityStatus {
        val day = DayBoundaries.of(now)
        val reasons = buildList {
            if (!habit.active) add(UnavailableReason.INACTIVE)
            if (facts.requiredLocationIds.isNotEmpty() && facts.currentLocationIds.none { it in facts.requiredLocationIds }) {
                add(UnavailableReason.LOCATION)
            }
            if (facts.windowIds.isNotEmpty() && facts.activeWindows.none { it.id in facts.windowIds && it.covers(day) }) {
                add(UnavailableReason.TIME_WINDOW)
            }
            // Cycling has no mode to match and never blocks here: the user has come looking.
            val state = facts.activityState
            if (habit.supportedModes.isNotEmpty() && state is ActivityState.Mode && state.mode !in habit.supportedModes) {
                add(UnavailableReason.ACTIVITY_MODE)
            }
            if (facts.completedTodayCount > 0) add(UnavailableReason.COMPLETED)
            // A cooldown of 0 means no restriction.
            val lastPrompted = facts.lastFiredOrDismissedMillis
            if (habit.cooldownMinutes > 0 && lastPrompted != null &&
                lastPrompted > now.toInstant().toEpochMilli() - habit.cooldownMinutes * 60 * 1000L
            ) {
                add(UnavailableReason.COOLDOWN)
            }
            if (facts.dailyCompletionCount >= habit.dailyLimit) add(UnavailableReason.DAILY_LIMIT)
        }
        return if (reasons.isEmpty()) AvailabilityStatus.Available else AvailabilityStatus.Unavailable(reasons)
    }

    private fun WindowEntity.covers(day: DayBoundaries): Boolean =
        startTime.toSecondOfDay() <= day.secondOfDay &&
            endTime.toSecondOfDay() >= day.secondOfDay &&
            (daysOfWeekBitmask and day.dayOfWeekBit) != 0
}
