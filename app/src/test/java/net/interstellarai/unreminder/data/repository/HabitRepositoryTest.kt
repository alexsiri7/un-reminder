package net.interstellarai.unreminder.data.repository

import net.interstellarai.unreminder.data.db.HabitDao
import net.interstellarai.unreminder.data.db.HabitLocationCrossRefDao
import net.interstellarai.unreminder.data.db.HabitWindowCrossRefDao
import net.interstellarai.unreminder.domain.model.ActivityMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertEquals
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class HabitRepositoryTest {

    private lateinit var habitDao: HabitDao
    private lateinit var crossRefDao: HabitLocationCrossRefDao
    private lateinit var windowCrossRefDao: HabitWindowCrossRefDao
    private lateinit var repo: HabitRepository

    // Wednesday 2026-11-18, 09:30:15 in Madrid (UTC+1).
    private val zone = ZoneId.of("Europe/Madrid")
    private val now = Instant.parse("2026-11-18T08:30:15Z")

    @Before
    fun setup() {
        habitDao = mockk()
        crossRefDao = mockk()
        windowCrossRefDao = mockk()
        repo = HabitRepository(habitDao, crossRefDao, windowCrossRefDao, Clock.fixed(now, zone))
    }

    @Test
    fun `getEligibleHabits with empty set uses sentinel -1L`() = runTest {
        coEvery { habitDao.getEligibleHabits(listOf(-1L), any(), any(), any(), any(), any(), any()) } returns emptyList()

        repo.getEligibleHabits(emptySet(), ActivityMode.SITTING)

        coVerify { habitDao.getEligibleHabits(listOf(-1L), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `getByIdOnce delegates to dao with correct id`() = runTest {
        coEvery { habitDao.getByIdOnce(5L) } returns null

        repo.getByIdOnce(5L)

        coVerify { habitDao.getByIdOnce(5L) }
    }

    @Test
    fun `getEligibleHabits with non-empty set passes ids directly`() = runTest {
        coEvery { habitDao.getEligibleHabits(listOf(1L, 2L), any(), any(), any(), any(), any(), any()) } returns emptyList()

        repo.getEligibleHabits(setOf(1L, 2L), ActivityMode.SITTING)

        coVerify { habitDao.getEligibleHabits(listOf(1L, 2L), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `getEligibleHabits reads every time argument from the injected clock in its zone`() = runTest {
        val completedCutoff = slot<Long>()
        val nowMillis = slot<Long>()
        val startOfDay = slot<Long>()
        val secondOfDay = slot<Int>()
        val dayOfWeekBit = slot<Int>()
        coEvery {
            habitDao.getEligibleHabits(
                any(), capture(completedCutoff), capture(nowMillis), capture(startOfDay),
                capture(secondOfDay), capture(dayOfWeekBit), any(),
            )
        } returns emptyList()

        repo.getEligibleHabits(emptySet(), ActivityMode.SITTING)

        val midnight = Instant.parse("2026-11-17T23:00:00Z").toEpochMilli()
        assertEquals(midnight, completedCutoff.captured)
        assertEquals(now.toEpochMilli(), nowMillis.captured)
        assertEquals(midnight, startOfDay.captured)
        assertEquals(9 * 3600 + 30 * 60 + 15, secondOfDay.captured)
        assertEquals(1 shl 2, dayOfWeekBit.captured)
    }

    @Test
    fun `getEligibleHabits passes the mode's persisted bit as the last dao arg`() = runTest {
        coEvery { habitDao.getEligibleHabits(any(), any(), any(), any(), any(), any(), 4) } returns emptyList()

        repo.getEligibleHabits(emptySet(), ActivityMode.TRANSPORT)

        coVerify { habitDao.getEligibleHabits(any(), any(), any(), any(), any(), any(), 4) }
    }
}
