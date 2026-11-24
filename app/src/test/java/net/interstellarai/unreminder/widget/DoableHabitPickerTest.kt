package net.interstellarai.unreminder.widget

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.domain.HabitAvailabilityService
import net.interstellarai.unreminder.domain.HabitOffer
import net.interstellarai.unreminder.domain.HabitOfferResolver
import net.interstellarai.unreminder.domain.DisplayTier
import net.interstellarai.unreminder.domain.model.ActivityMode
import net.interstellarai.unreminder.domain.model.ActivityResolution
import net.interstellarai.unreminder.domain.model.ActivityState
import net.interstellarai.unreminder.service.activity.ActivityRecognitionManager
import net.interstellarai.unreminder.service.notification.EmojiRotator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class DoableHabitPickerTest {

    private val habitRepository: HabitRepository = mockk()
    private val availabilityService: HabitAvailabilityService = mockk()
    private val habitOfferResolver: HabitOfferResolver = mockk()
    private val activityRecognitionManager: ActivityRecognitionManager = mockk()
    private val picker = DoableHabitPicker(
        habitRepository,
        availabilityService,
        habitOfferResolver,
        EmojiRotator(),
        activityRecognitionManager,
    )

    @Before
    fun setup() {
        coEvery { habitOfferResolver.offerFor(any(), any()) } returns HabitOffer(null, null, null)
        every { activityRecognitionManager.resolve() } returns
            ActivityResolution(ActivityState.Mode(ActivityMode.SITTING), null)
    }

    private fun habit(id: Long) = HabitEntity(id = id, name = "habit $id", dedicationLevel = 2)

    private fun givenHabits(habits: List<HabitEntity>, tiers: Map<Long, DisplayTier>) {
        every { habitRepository.getAll() } returns flowOf(habits)
        coEvery { availabilityService.computeDisplayTiers(habits) } returns tiers
    }

    @Test
    fun `picks only from the best tier that has a habit`() = runTest {
        val habits = (1L..4L).map { habit(it) }
        givenHabits(
            habits,
            mapOf(
                1L to DisplayTier.DONE_TODAY,
                2L to DisplayTier.DOABLE,
                3L to DisplayTier.DOABLE,
                4L to DisplayTier.RECENTLY_DISMISSED,
            ),
        )

        val picked = (1..50).map { picker.pick()!!.id }.toSet()

        assertEquals(setOf(2L, 3L), picked)
    }

    @Test
    fun `with every habit blocked it still offers the most actionable ones`() = runTest {
        val habits = (1L..4L).map { habit(it) }
        givenHabits(
            habits,
            mapOf(
                1L to DisplayTier.DONE_TODAY,
                2L to DisplayTier.OUT_OF_HOURS,
                3L to DisplayTier.ELSEWHERE,
                4L to DisplayTier.OUT_OF_HOURS,
            ),
        )

        val picked = (1..50).map { picker.pick()!!.id }.toSet()

        assertEquals(setOf(2L, 4L), picked)
    }

    @Test
    fun `carries the habit name, a stable emoji and the offered variant with its sprite tag`() = runTest {
        givenHabits(listOf(habit(7L)), mapOf(7L to DisplayTier.DOABLE))
        coEvery { habitOfferResolver.offerFor(match { it.id == 7L }, any()) } returns
            HabitOffer("variant 70", 70L, "chef_pan_flip")

        val first = picker.pick()
        val second = picker.pick()

        assertEquals(
            DoableHabit(
                id = 7L,
                name = "habit 7",
                emoji = EmojiRotator().pick(7L),
                text = "variant 70",
                variationId = 70L,
                spriteTag = "chef_pan_flip",
            ),
            first,
        )
        assertEquals(first, second)
    }

    @Test
    fun `a refresh only requests an offer and never completes it`() = runTest {
        givenHabits(listOf(habit(7L)), mapOf(7L to DisplayTier.DOABLE))
        coEvery { habitOfferResolver.offerFor(match { it.id == 7L }, any()) } returns HabitOffer(null, 70L, null)

        repeat(3) { picker.pick() }

        coVerify(exactly = 3) { habitOfferResolver.offerFor(match { it.id == 7L }, any()) }
        confirmVerified(habitOfferResolver)
    }

    @Test
    fun `the offer's text and variant pass through unchanged`() = runTest {
        givenHabits(listOf(habit(7L)), mapOf(7L to DisplayTier.DOABLE))
        coEvery { habitOfferResolver.offerFor(match { it.id == 7L }, any()) } returns HabitOffer("five minutes", null, null)

        val picked = picker.pick()!!

        assertEquals("five minutes", picked.text)
        assertNull(picked.variationId)
    }

    @Test
    fun `a null offer leaves the text empty rather than hiding the habit`() = runTest {
        givenHabits(listOf(habit(7L)), mapOf(7L to DisplayTier.DOABLE))
        coEvery { habitOfferResolver.offerFor(match { it.id == 7L }, any()) } returns HabitOffer(null, null, null)

        val picked = picker.pick()!!

        assertEquals(7L, picked.id)
        assertNull(picked.text)
    }

    @Test
    fun `offers nothing only when no habit is active`() = runTest {
        val paused = listOf(habit(1L), habit(2L))
        givenHabits(paused, emptyMap())
        assertNull(picker.pick())

        givenHabits(emptyList(), emptyMap())
        assertNull(picker.pick())
    }

    @Test
    fun `requests the offer for the resolved mode, reading cycling as sitting`() = runTest {
        givenHabits(listOf(habit(7L)), mapOf(7L to DisplayTier.DOABLE))
        coEvery { habitOfferResolver.offerFor(match { it.id == 7L }, ActivityMode.WALKING) } returns HabitOffer(null, 70L, null)
        coEvery { habitOfferResolver.offerFor(match { it.id == 7L }, ActivityMode.SITTING) } returns HabitOffer(null, 71L, null)

        every { activityRecognitionManager.resolve() } returns ActivityResolution(ActivityState.Mode(ActivityMode.WALKING), null)
        assertEquals(70L, picker.pick()!!.variationId)

        every { activityRecognitionManager.resolve() } returns ActivityResolution(ActivityState.Cycling, null)
        assertEquals(71L, picker.pick()!!.variationId)
    }
}
