package net.interstellarai.unreminder.domain

import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.domain.DedicationLadder.Promotion
import net.interstellarai.unreminder.domain.model.TriggerStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class DedicationLadderTest {

    private fun habit(level: Int, autoAdjust: Boolean = true, active: Boolean = true) = HabitEntity(
        name = "meditation",
        dedicationLevel = level,
        autoAdjustLevel = autoAdjust,
        active = active,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )

    private fun requirementAt(level: Int) = DedicationLadder.promotionFor(habit(level)) as Promotion.AfterCompletions

    @Test
    fun `there is one label per level`() {
        assertEquals(DedicationLadder.LEVEL_COUNT, DedicationLadder.LEVEL_LABELS.size)
    }

    @Test
    fun `level 0 climbs on its first completion`() {
        assertEquals(Promotion.OnCompletion, DedicationLadder.promotionFor(habit(0)))
    }

    @Test
    fun `each level from 1 to 4 needs its completion count within its window`() {
        listOf(
            1 to Promotion.AfterCompletions(3, Duration.ofDays(7)),
            2 to Promotion.AfterCompletions(5, Duration.ofDays(7)),
            3 to Promotion.AfterCompletions(10, Duration.ofDays(14)),
            4 to Promotion.AfterCompletions(20, Duration.ofDays(28)),
        ).forEach { (level, expected) ->
            val requirement = requirementAt(level)
            assertEquals("level $level", expected, requirement)
            assertTrue("level $level", requirement.isMetBy(expected.count))
            assertFalse("level $level", requirement.isMetBy(expected.count - 1))
        }
    }

    @Test
    fun `the window opens that long before now`() {
        val now = Instant.parse("2026-11-18T09:30:00Z")
        assertEquals(Instant.parse("2026-11-04T09:30:00Z"), requirementAt(3).windowStart(now))
    }

    @Test
    fun `the top level cannot climb`() {
        assertNull(DedicationLadder.promotionFor(habit(DedicationLadder.MAX_LEVEL)))
    }

    @Test
    fun `a habit without auto-adjust never climbs`() {
        assertNull(DedicationLadder.promotionFor(habit(0, autoAdjust = false)))
    }

    @Test
    fun `three dismissals in a row are a demotion streak`() {
        assertTrue(DedicationLadder.isDemotionStreak(List(3) { TriggerStatus.DISMISSED }))
    }

    @Test
    fun `fewer than three dismissals are not a streak`() {
        assertFalse(DedicationLadder.isDemotionStreak(List(2) { TriggerStatus.DISMISSED }))
    }

    @Test
    fun `any other status breaks the streak`() {
        TriggerStatus.entries.filter { it != TriggerStatus.DISMISSED }.forEach { other ->
            val recent = listOf(TriggerStatus.DISMISSED, other, TriggerStatus.DISMISSED)
            assertFalse("$other", DedicationLadder.isDemotionStreak(recent))
        }
    }

    @Test
    fun `a demoted habit falls one level`() {
        assertEquals(1, DedicationLadder.demotedLevel(habit(2)))
        assertEquals(0, DedicationLadder.demotedLevel(habit(1)))
    }

    @Test
    fun `level 0 is the floor`() {
        assertNull(DedicationLadder.demotedLevel(habit(0)))
    }

    @Test
    fun `an inactive or manually levelled habit is never demoted`() {
        assertNull(DedicationLadder.demotedLevel(habit(2, active = false)))
        assertNull(DedicationLadder.demotedLevel(habit(2, autoAdjust = false)))
    }
}
