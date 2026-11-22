package net.interstellarai.unreminder.data.repository

import net.interstellarai.unreminder.data.db.HabitDao
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.HabitLocationCrossRef
import net.interstellarai.unreminder.data.db.HabitLocationCrossRefDao
import net.interstellarai.unreminder.data.db.HabitWindowCrossRef
import net.interstellarai.unreminder.data.db.HabitWindowCrossRefDao
import net.interstellarai.unreminder.data.db.bit
import net.interstellarai.unreminder.domain.DayBoundaries
import net.interstellarai.unreminder.domain.model.ActivityMode
import kotlinx.coroutines.flow.Flow
import java.time.Clock
import java.time.Instant
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HabitRepository @Inject constructor(
    private val habitDao: HabitDao,
    private val crossRefDao: HabitLocationCrossRefDao,
    private val windowCrossRefDao: HabitWindowCrossRefDao,
    private val clock: Clock,
) {
    fun getAll(): Flow<List<HabitEntity>> = habitDao.getAll()

    fun getAllActive(): Flow<List<HabitEntity>> = habitDao.getAllActive()

    fun getById(id: Long): Flow<HabitEntity?> = habitDao.getById(id)

    suspend fun insert(habit: HabitEntity): Long = habitDao.insert(habit)

    suspend fun update(habit: HabitEntity) = habitDao.update(habit.copy(updatedAt = Instant.now()))

    suspend fun delete(habit: HabitEntity) = habitDao.delete(habit)

    suspend fun getByIdOnce(id: Long): HabitEntity? = habitDao.getByIdOnce(id)

    suspend fun getEligibleHabits(
        currentLocationIds: Set<Long>,
        mode: ActivityMode
    ): List<HabitEntity> {
        val now = ZonedDateTime.now(clock)
        val day = DayBoundaries.of(now)
        // COMPLETED today: excluded until midnight (done for the day).
        val completedCutoff = day.startOfDayMillis
        // "now" is passed so the DAO can correlate per-habit cooldown_minutes (see HabitDao.kt).
        val nowEpochMillis = now.toInstant().toEpochMilli()
        // Per-habit daily cap boundary: same epoch as completedCutoff today, kept as a
        // distinct named param so the SQL stays self-documenting if cooldown semantics diverge.
        val startOfDayCutoff = completedCutoff
        // Room crashes if IN-clause receives an empty list. Use an impossible ID (-1) so the
        // clause is syntactically valid but never matches any real habit row.
        val ids = if (currentLocationIds.isEmpty()) listOf(-1L) else currentLocationIds.toList()
        return habitDao.getEligibleHabits(
            ids,
            completedCutoff,
            nowEpochMillis,
            startOfDayCutoff,
            day.secondOfDay,
            day.dayOfWeekBit,
            mode.bit
        )
    }

    suspend fun getLocationIds(habitId: Long): List<Long> =
        crossRefDao.getLocationIdsForHabit(habitId)

    suspend fun setLocations(habitId: Long, locationIds: Set<Long>) {
        crossRefDao.deleteByHabitId(habitId)
        crossRefDao.insertAll(locationIds.map { HabitLocationCrossRef(habitId = habitId, locationId = it) })
    }

    suspend fun getWindowIds(habitId: Long): List<Long> =
        windowCrossRefDao.getWindowIdsForHabit(habitId)

    suspend fun setWindows(habitId: Long, windowIds: Set<Long>) {
        windowCrossRefDao.deleteByHabitId(habitId)
        windowCrossRefDao.insertAll(windowIds.map { HabitWindowCrossRef(habitId = habitId, windowId = it) })
    }
}
