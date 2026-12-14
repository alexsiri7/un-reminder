package net.interstellarai.unreminder.data.db

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import net.interstellarai.unreminder.domain.model.ActivityMode
import net.interstellarai.unreminder.domain.model.NotificationStyle
import net.interstellarai.unreminder.domain.model.TriggerStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
class TriggerDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var habitDao: HabitDao
    private lateinit var triggerDao: TriggerDao

    private val midnightMillis: Long = LocalDate.now()
        .atStartOfDay(ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
        habitDao = db.habitDao()
        triggerDao = db.triggerDao()
    }

    @After
    fun tearDown() { db.close() }

    private suspend fun insertHabit(name: String): Long =
        habitDao.insert(HabitEntity(name = name, dailyLimit = 5))

    private suspend fun insertTrigger(habitId: Long?, status: TriggerStatus, firedAtMillis: Long): Long =
        triggerDao.insert(
            TriggerEntity(
                habitId = habitId,
                scheduledAt = Instant.ofEpochMilli(midnightMillis),
                firedAt = Instant.ofEpochMilli(firedAtMillis),
                status = status
            )
        )

    // Growth counters (#292). Absolute epoch millis and a hardcoded offset keep these independent
    // of the machine's zone: at UTC-8 a local day starts at 08:00 UTC, so every case below is
    // bucketed differently by a correct implementation than by plain UTC bucketing.
    private val offsetMillisUtcMinus8: Long = -8 * 60 * 60 * 1000L

    private fun utcMillis(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilli()

    @Test
    fun `getRecordedChangedSince returns triggers fired or answered since, and nothing older or unfired`() = runTest {
        val since = Instant.parse("2026-12-10T12:00:00Z")
        fun row(status: TriggerStatus, firedAt: String?, outcomeAt: String?) = TriggerEntity(
            scheduledAt = Instant.parse("2026-12-09T00:00:00Z"),
            status = status,
            firedAt = firedAt?.let(Instant::parse),
            outcomeAt = outcomeAt?.let(Instant::parse),
        )
        val firedSince = triggerDao.insert(row(TriggerStatus.FIRED, "2026-12-10T12:00:00Z", null))
        val answeredSince = triggerDao.insert(row(TriggerStatus.COMPLETED, "2026-12-10T08:00:00Z", "2026-12-10T13:00:00Z"))
        triggerDao.insert(row(TriggerStatus.DISMISSED, "2026-12-10T08:00:00Z", "2026-12-10T11:59:59Z"))
        triggerDao.insert(row(TriggerStatus.COMPLETED, null, null))
        triggerDao.insert(row(TriggerStatus.SCHEDULED, null, null).copy(scheduledAt = Instant.parse("2026-12-11T00:00:00Z")))

        val changed = triggerDao.getRecordedChangedSince(since.toEpochMilli()).map { it.id }

        assertEquals(setOf(firedSince, answeredSince), changed.toSet())
    }

    @Test
    fun `countDailyCompletionsSince excludes DISMISSED triggers`() = runTest {
        // With buggy SQL: COUNT=1 >= 1 → would exceed daily limit.
        // With fixed SQL: COUNT=0 → DISMISSED does not consume quota.
        val habitId = insertHabit("hDismissed")
        insertTrigger(habitId, TriggerStatus.DISMISSED, midnightMillis)

        val count = triggerDao.countDailyCompletionsSince(habitId, midnightMillis)

        assertEquals("DISMISSED must not count toward daily limit", 0, count)
    }

    @Test
    fun `countDailyCompletionsSince counts COMPLETED triggers`() = runTest {
        // Mutation check: same firedAt as the DISMISSED test — only status differs.
        val habitId = insertHabit("hCompleted")
        insertTrigger(habitId, TriggerStatus.COMPLETED, midnightMillis)

        val count = triggerDao.countDailyCompletionsSince(habitId, midnightMillis)

        assertEquals(1, count)
    }

    @Test
    fun `countDailyCompletionsSince does not count FIRED triggers`() = runTest {
        val habitId = insertHabit("hFired")
        insertTrigger(habitId, TriggerStatus.FIRED, midnightMillis)

        val count = triggerDao.countDailyCompletionsSince(habitId, midnightMillis)

        assertEquals("FIRED (timed-out) must not consume daily quota", 0, count)
    }

    @Test
    fun `countDailyCompletionsSince counts only COMPLETED not FIRED or DISMISSED`() = runTest {
        val habitId = insertHabit("hMixed")
        insertTrigger(habitId, TriggerStatus.COMPLETED, midnightMillis)
        insertTrigger(habitId, TriggerStatus.FIRED, midnightMillis + 1)
        insertTrigger(habitId, TriggerStatus.DISMISSED, midnightMillis + 2)

        val count = triggerDao.countDailyCompletionsSince(habitId, midnightMillis)

        assertEquals("Only COMPLETED counts; FIRED and DISMISSED must not", 1, count)
    }

    @Test
    fun `countDailyCompletionsSince excludes triggers before the cutoff`() = runTest {
        val habitId = insertHabit("hOld")
        // 1ms before cutoff — must not be counted
        insertTrigger(habitId, TriggerStatus.COMPLETED, midnightMillis - 1)

        val count = triggerDao.countDailyCompletionsSince(habitId, midnightMillis)

        assertEquals("Triggers before cutoff must not count", 0, count)
    }

    @Test
    fun `daysWithAnyCompletion counts two completions on the same local day once`() = runTest {
        val habitId = insertHabit("hSameDay")
        // Local 2026-01-15 08:00 and 19:00 — one local day, two different UTC days.
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-15T16:00:00Z"))
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T03:00:00Z"))

        val days = triggerDao.daysWithAnyCompletion(offsetMillisUtcMinus8).first()

        assertEquals("Same local day must count once", 1, days)
    }

    @Test
    fun `daysWithAnyCompletion counts completions spanning local midnight as two days`() = runTest {
        val habitId = insertHabit("hMidnight")
        // Local 2026-01-15 23:59 and 2026-01-16 00:01 — same UTC day, two local days.
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T07:59:00Z"))
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T08:01:00Z"))

        val days = triggerDao.daysWithAnyCompletion(offsetMillisUtcMinus8).first()

        assertEquals("Crossing local midnight must count twice", 2, days)
    }

    @Test
    fun `daysWithAnyCompletion buckets a late local evening completion to that local day`() = runTest {
        val habitId = insertHabit("hEvening")
        // Local 2026-01-15 22:00 and 2026-01-16 10:00 — both land on 2026-01-16 in UTC.
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T06:00:00Z"))
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T18:00:00Z"))

        val days = triggerDao.daysWithAnyCompletion(offsetMillisUtcMinus8).first()

        assertEquals("Late local evening belongs to the local day, not the next UTC day", 2, days)
    }

    @Test
    fun `growth counters ignore DISMISSED and FIRED triggers`() = runTest {
        val habitId = insertHabit("hNotCompleted")
        insertTrigger(habitId, TriggerStatus.DISMISSED, utcMillis("2026-01-15T16:00:00Z"))
        insertTrigger(habitId, TriggerStatus.FIRED, utcMillis("2026-01-16T16:00:00Z"))

        assertEquals(0, triggerDao.daysWithAnyCompletion(offsetMillisUtcMinus8).first())
        assertEquals(0, triggerDao.daysWithHabitCompletion(habitId, offsetMillisUtcMinus8).first())
        assertEquals(0, triggerDao.totalCompletionsForHabit(habitId).first())
    }

    @Test
    fun `a null habit_id completion counts overall but for no habit`() = runTest {
        val habitId = insertHabit("hOwned")
        insertTrigger(null, TriggerStatus.COMPLETED, utcMillis("2026-01-15T16:00:00Z"))
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T16:00:00Z"))

        assertEquals(2, triggerDao.daysWithAnyCompletion(offsetMillisUtcMinus8).first())
        assertEquals(1, triggerDao.daysWithHabitCompletion(habitId, offsetMillisUtcMinus8).first())
        assertEquals(1, triggerDao.totalCompletionsForHabit(habitId).first())
    }

    @Test
    fun `totalCompletionsForHabit counts every completion including several on one day`() = runTest {
        val habitId = insertHabit("hTotal")
        val otherHabitId = insertHabit("hOther")
        // Three completions inside local 2026-01-15, plus one on the next local day.
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-15T16:00:00Z"))
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-15T20:00:00Z"))
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T03:00:00Z"))
        insertTrigger(habitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T16:00:00Z"))
        insertTrigger(otherHabitId, TriggerStatus.COMPLETED, utcMillis("2026-01-16T16:00:00Z"))

        assertEquals(4, triggerDao.totalCompletionsForHabit(habitId).first())
        assertEquals(2, triggerDao.daysWithHabitCompletion(habitId, offsetMillisUtcMinus8).first())
    }

    @Test
    fun `countAnyCompletionsSince counts completions of any habit after the cutoff`() = runTest {
        val habitId = insertHabit("hToday")
        insertTrigger(habitId, TriggerStatus.COMPLETED, midnightMillis - 1)

        assertEquals(0, triggerDao.countAnyCompletionsSince(midnightMillis).first())

        insertTrigger(null, TriggerStatus.COMPLETED, midnightMillis)

        assertEquals(1, triggerDao.countAnyCompletionsSince(midnightMillis).first())
    }

    @Test
    fun `getFiredIds returns only triggers still awaiting an outcome`() = runTest {
        val habitId = insertHabit("hOutstanding")
        val firedId = insertTrigger(habitId, TriggerStatus.FIRED, midnightMillis)
        insertTrigger(habitId, TriggerStatus.SCHEDULED, midnightMillis)
        insertTrigger(habitId, TriggerStatus.COMPLETED, midnightMillis)
        insertTrigger(habitId, TriggerStatus.DISMISSED, midnightMillis)
        insertTrigger(habitId, TriggerStatus.EXPIRED, midnightMillis)
        insertTrigger(habitId, TriggerStatus.LATER, midnightMillis)
        insertTrigger(habitId, TriggerStatus.OPENED, midnightMillis)

        assertEquals(listOf(firedId), triggerDao.getFiredIds())
    }

    @Test
    fun `an EXPIRED trigger still holds the habit cooldown`() = runTest {
        val habitId = insertHabit("hExpiredCooldown")
        insertTrigger(habitId, TriggerStatus.EXPIRED, midnightMillis)

        assertEquals(midnightMillis, triggerDao.getLastFiredOrDismissedForHabit(habitId))
    }

    @Test
    fun `a LATER trigger still holds the habit cooldown`() = runTest {
        val habitId = insertHabit("hLaterCooldown")
        insertTrigger(habitId, TriggerStatus.LATER, midnightMillis)

        assertEquals(midnightMillis, triggerDao.getLastFiredOrDismissedForHabit(habitId))
    }

    @Test
    fun `an OPENED trigger still holds the habit cooldown`() = runTest {
        val habitId = insertHabit("hOpenedCooldown")
        insertTrigger(habitId, TriggerStatus.OPENED, midnightMillis)

        assertEquals(midnightMillis, triggerDao.getLastFiredOrDismissedForHabit(habitId))
    }

    // Selection weight reads getLastFiredForHabit; a LATER trigger counts as the last prompt,
    // so the habit re-enters the pool at the weight of a habit just nudged.
    @Test
    fun `getLastFiredForHabit returns the fired_at of a LATER trigger`() = runTest {
        val habitId = insertHabit("hLaterWeight")
        insertTrigger(habitId, TriggerStatus.LATER, midnightMillis)

        assertEquals(midnightMillis, triggerDao.getLastFiredForHabit(habitId))
    }

    @Test
    fun `markExpiredIfUnanswered expires a trigger still awaiting an outcome`() = runTest {
        val habitId = insertHabit("hUnanswered")
        val id = insertTrigger(habitId, TriggerStatus.FIRED, midnightMillis)

        triggerDao.markExpiredIfUnanswered(id, 0L)

        assertEquals(TriggerStatus.EXPIRED, triggerDao.getById(id)?.status)
    }

    // The sweep reads outstanding ids, then writes; another writer can record a real outcome in
    // between, and that outcome must survive.
    @Test
    fun `markExpiredIfUnanswered leaves an outcome recorded by another writer alone`() = runTest {
        val habitId = insertHabit("hRaced")
        val completedId = insertTrigger(habitId, TriggerStatus.COMPLETED, midnightMillis)
        val dismissedId = insertTrigger(habitId, TriggerStatus.DISMISSED, midnightMillis)

        triggerDao.markExpiredIfUnanswered(completedId, 0L)
        triggerDao.markExpiredIfUnanswered(dismissedId, 0L)

        assertEquals(TriggerStatus.COMPLETED, triggerDao.getById(completedId)?.status)
        assertEquals(TriggerStatus.DISMISSED, triggerDao.getById(dismissedId)?.status)
    }

    @Test
    fun `updateStatusIf records COMPLETED over FIRED and returns 1`() = runTest {
        val habitId = insertHabit("hGuardFired")
        val id = insertTrigger(habitId, TriggerStatus.FIRED, midnightMillis)

        val changed = triggerDao.updateStatusIf(id, "COMPLETED", listOf("FIRED", "OPENED"), 0L)

        assertEquals(1, changed)
        assertEquals(TriggerStatus.COMPLETED, triggerDao.getById(id)?.status)
    }

    @Test
    fun `updateStatusIf upgrades OPENED to COMPLETED`() = runTest {
        val habitId = insertHabit("hGuardOpened")
        val id = insertTrigger(habitId, TriggerStatus.OPENED, midnightMillis)

        val changed = triggerDao.updateStatusIf(id, "COMPLETED", listOf("FIRED", "OPENED"), 0L)

        assertEquals(1, changed)
        assertEquals(TriggerStatus.COMPLETED, triggerDao.getById(id)?.status)
    }

    @Test
    fun `updateStatusIf refuses to overwrite OPENED with DISMISSED`() = runTest {
        val habitId = insertHabit("hGuardOpenedDismiss")
        val id = insertTrigger(habitId, TriggerStatus.OPENED, midnightMillis)

        val changed = triggerDao.updateStatusIf(id, "DISMISSED", listOf("FIRED"), 0L)

        assertEquals(0, changed)
        assertEquals(TriggerStatus.OPENED, triggerDao.getById(id)?.status)
    }

    @Test
    fun `updateStatusIf refuses to overwrite a resolved outcome`() = runTest {
        val habitId = insertHabit("hGuardResolved")
        val id = insertTrigger(habitId, TriggerStatus.COMPLETED, midnightMillis)

        val changed = triggerDao.updateStatusIf(id, "DISMISSED", listOf("FIRED"), 0L)

        assertEquals(0, changed)
        assertEquals(TriggerStatus.COMPLETED, triggerDao.getById(id)?.status)
    }

    @Test
    fun `updateFired stores the action_url delivered with the prompt`() = runTest {
        val habitId = insertHabit("hSing")
        val withVideo = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))
        val withoutVideo = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))
        val url = "https://www.youtube.com/results?search_query=C+major+vocal+scale"

        triggerDao.updateFired(withVideo, TriggerStatus.FIRED.name, midnightMillis, habitId, "Sing the scale", url, NotificationStyle.SPRITE.name, null, null, ActivityMode.SITTING.name, 0, null)
        triggerDao.updateFired(withoutVideo, TriggerStatus.FIRED.name, midnightMillis, habitId, "Breathe", null, NotificationStyle.SPRITE.name, null, null, ActivityMode.SITTING.name, 0, null)

        val fired = triggerDao.getById(withVideo)
        assertEquals("Sing the scale", fired?.generatedPrompt)
        assertEquals(url, fired?.actionUrl)
        assertNull(triggerDao.getById(withoutVideo)?.actionUrl)
    }

    @Test
    fun `updateFired stores the style`() = runTest {
        val habitId = insertHabit("hStyle")
        val bigPicture = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))
        val textOnly = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))

        triggerDao.updateFired(bigPicture, TriggerStatus.FIRED.name, midnightMillis + 2_000L, habitId, "Breathe", null, NotificationStyle.BIG_PICTURE.name, null, null, ActivityMode.SITTING.name, 0, null)
        triggerDao.updateFired(textOnly, TriggerStatus.FIRED.name, midnightMillis + 1_000L, habitId, "Stretch", null, NotificationStyle.TEXT_ONLY.name, null, null, ActivityMode.SITTING.name, 0, null)

        assertEquals(NotificationStyle.BIG_PICTURE, triggerDao.getById(bigPicture)?.style)
        assertEquals(NotificationStyle.TEXT_ONLY, triggerDao.getById(textOnly)?.style)
    }

    @Test
    fun `updateFired stores the sprite tag delivered with the prompt`() = runTest {
        val habitId = insertHabit("hSprite")
        val tagged = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))
        val untagged = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))

        triggerDao.updateFired(tagged, TriggerStatus.FIRED.name, midnightMillis, habitId, "Breathe", null, NotificationStyle.SPRITE.name, "wizard_starry_robe", null, ActivityMode.SITTING.name, 0, null)
        triggerDao.updateFired(untagged, TriggerStatus.FIRED.name, midnightMillis, habitId, "Stretch", null, NotificationStyle.SPRITE.name, null, null, ActivityMode.SITTING.name, 0, null)

        assertEquals("wizard_starry_robe", triggerDao.getById(tagged)?.spriteTag)
        assertNull(triggerDao.getById(untagged)?.spriteTag)
    }

    @Test
    fun `updateFired stores the variation id delivered with the prompt`() = runTest {
        val habitId = insertHabit("hVariation")
        val fromPool = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))
        val fallback = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))

        triggerDao.updateFired(fromPool, TriggerStatus.FIRED.name, midnightMillis, habitId, "Breathe", null, NotificationStyle.SPRITE.name, null, 77L, ActivityMode.SITTING.name, 0, null)
        triggerDao.updateFired(fallback, TriggerStatus.FIRED.name, midnightMillis, habitId, "Stretch", null, NotificationStyle.SPRITE.name, null, null, ActivityMode.SITTING.name, 0, null)

        assertEquals(77L, triggerDao.getById(fromPool)?.variationId)
        assertNull(triggerDao.getById(fallback)?.variationId)
    }

    @Test
    fun `updateFired stores the activity mode, dedication level and location`() = runTest {
        val habitId = insertHabit("hContext")
        val atPlace = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))
        val nowhere = triggerDao.insert(TriggerEntity(scheduledAt = Instant.ofEpochMilli(midnightMillis)))

        triggerDao.updateFired(atPlace, TriggerStatus.FIRED.name, midnightMillis, habitId, "Breathe", null, NotificationStyle.SPRITE.name, null, null, ActivityMode.WALKING.name, 3, 9L)
        triggerDao.updateFired(nowhere, TriggerStatus.FIRED.name, midnightMillis, habitId, "Stretch", null, NotificationStyle.SPRITE.name, null, null, ActivityMode.TRANSPORT.name, 0, null)

        val fired = triggerDao.getById(atPlace)
        assertEquals(ActivityMode.WALKING, fired?.activityMode)
        assertEquals(3, fired?.dedicationLevel)
        assertEquals(9L, fired?.locationId)
        assertEquals(ActivityMode.TRANSPORT, triggerDao.getById(nowhere)?.activityMode)
        assertNull(triggerDao.getById(nowhere)?.locationId)
    }

    @Test
    fun `an outcome write stamps when it was recorded and a refused one does not`() = runTest {
        val habitId = insertHabit("hOutcomeAt")
        val answered = insertTrigger(habitId, TriggerStatus.FIRED, midnightMillis)
        val resolved = insertTrigger(habitId, TriggerStatus.FIRED, midnightMillis)
        val expired = insertTrigger(habitId, TriggerStatus.FIRED, midnightMillis)
        val dismissed = insertTrigger(habitId, TriggerStatus.SCHEDULED, midnightMillis)

        triggerDao.updateStatusIf(answered, "COMPLETED", listOf("FIRED", "OPENED"), midnightMillis + 1_000L)
        triggerDao.updateStatusIf(resolved, "OPENED", listOf("FIRED"), midnightMillis + 2_000L)
        triggerDao.updateStatusIf(resolved, "DISMISSED", listOf("FIRED"), midnightMillis + 3_000L)
        triggerDao.markExpiredIfUnanswered(expired, midnightMillis + 4_000L)
        triggerDao.updateStatus(dismissed, "DISMISSED", midnightMillis + 5_000L)

        assertEquals(Instant.ofEpochMilli(midnightMillis + 1_000L), triggerDao.getById(answered)?.outcomeAt)
        assertEquals(Instant.ofEpochMilli(midnightMillis + 2_000L), triggerDao.getById(resolved)?.outcomeAt)
        assertEquals(Instant.ofEpochMilli(midnightMillis + 4_000L), triggerDao.getById(expired)?.outcomeAt)
        assertEquals(Instant.ofEpochMilli(midnightMillis + 5_000L), triggerDao.getById(dismissed)?.outcomeAt)
    }
}
