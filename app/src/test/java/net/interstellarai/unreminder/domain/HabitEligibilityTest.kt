package net.interstellarai.unreminder.domain

import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.WindowEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class HabitEligibilityTest {

    // Wednesday 2026-11-18, 09:30 in Madrid (UTC+1).
    private val now = ZonedDateTime.of(2026, 11, 18, 9, 30, 0, 0, ZoneId.of("Europe/Madrid"))

    private val monday = 1 shl 0
    private val wednesday = 1 shl 2

    private val habit = HabitEntity(
        id = 1L,
        name = "meditation",
        descriptionLadder = listOf("3 deep breaths"),
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        cooldownMinutes = 0,
    )

    private fun window(id: Long, start: String, end: String, days: Int) =
        WindowEntity(id = id, startTime = LocalTime.parse(start), endTime = LocalTime.parse(end), daysOfWeekBitmask = days)

    private fun evaluateWith(vararg windows: WindowEntity, windowIds: Set<Long> = windows.map { it.id }.toSet()) =
        HabitEligibility.evaluate(habit, EligibilityFacts(windowIds = windowIds, activeWindows = windows.toList()), now)

    private val outsideWindow = AvailabilityStatus.Unavailable(listOf(UnavailableReason.TIME_WINDOW))

    @Test
    fun `a habit inside one of its windows on a listed weekday is available`() {
        assertEquals(AvailabilityStatus.Available, evaluateWith(window(1L, "09:00", "10:00", wednesday)))
    }

    @Test
    fun `window bounds are inclusive at both ends`() {
        assertEquals(AvailabilityStatus.Available, evaluateWith(window(1L, "09:30", "09:30", wednesday)))
    }

    @Test
    fun `a habit outside every one of its windows is blocked by TIME_WINDOW`() {
        assertEquals(
            outsideWindow,
            evaluateWith(window(1L, "07:00", "09:29:59", wednesday), window(2L, "09:30:01", "12:00", wednesday)),
        )
    }

    @Test
    fun `a window covering the hour on another weekday does not count`() {
        assertEquals(outsideWindow, evaluateWith(window(1L, "09:00", "10:00", monday)))
    }

    @Test
    fun `an active window the habit is not assigned to does not count`() {
        assertEquals(outsideWindow, evaluateWith(window(2L, "09:00", "10:00", wednesday), windowIds = setOf(1L)))
    }

    @Test
    fun `a habit assigned windows none of which are active is blocked by TIME_WINDOW`() {
        assertEquals(outsideWindow, evaluateWith(windowIds = setOf(1L)))
    }

    @Test
    fun `the time is read in the zone of the instant given`() {
        // 09:30 in Madrid is 08:30 UTC, outside a window that opens at 09:00.
        val utc = now.withZoneSameInstant(ZoneId.of("UTC"))
        val facts = EligibilityFacts(windowIds = setOf(1L), activeWindows = listOf(window(1L, "09:00", "10:00", wednesday)))
        assertEquals(outsideWindow, HabitEligibility.evaluate(habit, facts, utc))
    }

    @Test
    fun `day boundaries are midnight, seconds since midnight and the weekday bit in the given zone`() {
        assertEquals(
            DayBoundaries(
                startOfDayMillis = Instant.parse("2026-11-17T23:00:00Z").toEpochMilli(),
                secondOfDay = 9 * 3600 + 30 * 60,
                dayOfWeekBit = wednesday,
            ),
            DayBoundaries.of(now),
        )
    }
}
