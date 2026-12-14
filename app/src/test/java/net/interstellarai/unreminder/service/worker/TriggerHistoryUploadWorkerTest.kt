package net.interstellarai.unreminder.service.worker

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.interstellarai.unreminder.data.db.AppDatabase
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.TriggerEntity
import net.interstellarai.unreminder.data.repository.TriggerHistoryUploadRepository
import net.interstellarai.unreminder.domain.model.TriggerStatus
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** How the daily upload keeps its place across tokens, clock races and failed attempts. */
@RunWith(RobolectricTestRunner::class)
class TriggerHistoryUploadWorkerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val clock = SettableClock(Instant.parse("2026-12-14T09:00:00Z"))
    private val uploads = mutableListOf<Pair<String, JSONObject>>()
    private var uploadFailure: Exception? = null
    private val proxyClient: RequestyProxyClient = mockk {
        coEvery { uploadHistory(any(), any(), any()) } answers {
            uploadFailure?.let { throw it }
            uploads += thirdArg<String>() to firstArg<JSONObject>()
        }
    }
    private var discardsRejected = false
    private lateinit var db: AppDatabase
    private lateinit var uploadRepository: TriggerHistoryUploadRepository
    private var habitId = 0L

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        uploadRepository = TriggerHistoryUploadRepository(
            PreferenceDataStoreFactory.create { File(tmp.root, "settings.preferences_pb") }
        )
        habitId = db.habitDao().insert(HabitEntity(name = "stretch"))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `a new token's first upload sends every trigger, including those sent under the old one`() = runBlocking {
        val early = insertFired(clock.now.minus(Duration.ofHours(3)))
        assertEquals(Result.success(), worker(TOKEN_A).doWork())

        clock.now = clock.now.plus(Duration.ofDays(1))
        val later = insertFired(clock.now.minus(Duration.ofHours(3)))
        assertEquals(Result.success(), worker(TOKEN_B).doWork())

        val (token, body) = uploads.last()
        assertEquals(TOKEN_B, token)
        assertEquals(setOf(early, later), triggerIds(body))
    }

    @Test
    fun `a trigger stamped just before an upload began but stored after it goes out next time`() = runBlocking {
        val uploadStart = clock.now
        assertEquals(Result.success(), worker(TOKEN_A).doWork())
        val straggler = insertFired(uploadStart.minusSeconds(30))

        clock.now = clock.now.plus(Duration.ofDays(1))
        assertEquals(Result.success(), worker(TOKEN_A).doWork())

        assertEquals(setOf(straggler), triggerIds(uploads.last().second))
    }

    @Test
    fun `a server error is retried without losing anything`() = runBlocking {
        assertRetriedWithoutLoss(WorkerError(503, "unavailable"))
    }

    @Test
    fun `an unreachable Worker is retried without losing anything`() = runBlocking {
        assertRetriedWithoutLoss(IOException("offline"))
    }

    @Test
    fun `a rejected self-registered token is discarded and the upload retried without losing anything`() = runBlocking {
        discardsRejected = true
        assertRetriedWithoutLoss(WorkerAuthException())
    }

    @Test
    fun `a rejected pasted token fails the upload`() = runBlocking {
        insertFired(clock.now.minus(Duration.ofHours(3)))
        uploadFailure = WorkerAuthException()

        assertEquals(Result.failure(), worker(TOKEN_A).doWork())
        assertNull(uploadRepository.lastUploadedAt.first())
    }

    @Test
    fun `a client error fails the upload`() = runBlocking {
        insertFired(clock.now.minus(Duration.ofHours(3)))
        uploadFailure = WorkerError(400, "bad request")

        assertEquals(Result.failure(), worker(TOKEN_A).doWork())
        assertNull(uploadRepository.lastUploadedAt.first())
    }

    @Test
    fun `an unexpected error fails the upload`() = runBlocking {
        insertFired(clock.now.minus(Duration.ofHours(3)))
        uploadFailure = IllegalStateException("boom")

        assertEquals(Result.failure(), worker(TOKEN_A).doWork())
        assertNull(uploadRepository.lastUploadedAt.first())
    }

    /** The failed attempt is retried, and the next successful one still sends what it held. */
    private suspend fun assertRetriedWithoutLoss(failure: Exception) {
        assertEquals(Result.success(), worker(TOKEN_A).doWork())
        clock.now = clock.now.plus(Duration.ofDays(1))
        val pending = insertFired(clock.now.minus(Duration.ofHours(3)))

        uploadFailure = failure
        assertEquals(Result.retry(), worker(TOKEN_A).doWork())

        uploadFailure = null
        clock.now = clock.now.plus(Duration.ofDays(1))
        assertEquals(Result.success(), worker(TOKEN_A).doWork())
        assertEquals(setOf(pending), triggerIds(uploads.last().second))
    }

    private fun worker(token: String) = TriggerHistoryUploadWorker(
        app,
        mockk(relaxed = true),
        "https://worker.example",
        mockk {
            coEvery { ensureToken(any()) } returns token
            coEvery { discardRejected(token) } answers { discardsRejected }
        },
        proxyClient,
        uploadRepository,
        db.triggerDao(),
        db.habitDao(),
        db.windowDao(),
        db.locationDao(),
        clock,
    )

    private suspend fun insertFired(firedAt: Instant): Long = db.triggerDao().insert(
        TriggerEntity(
            habitId = habitId,
            scheduledAt = firedAt.minusSeconds(60),
            firedAt = firedAt,
            status = TriggerStatus.FIRED,
            source = "random_interval",
        )
    )

    private fun triggerIds(body: JSONObject): Set<Long> {
        val triggers = body.getJSONArray("triggers")
        return List(triggers.length()) { triggers.getJSONObject(it).getLong("id") }.toSet()
    }

    private class SettableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
    }

    private companion object {
        const val TOKEN_A = "token-a"
        const val TOKEN_B = "token-b"
    }
}
