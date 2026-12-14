package net.interstellarai.unreminder.service.worker

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import net.interstellarai.unreminder.data.db.AppDatabase
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.LocationEntity
import net.interstellarai.unreminder.data.db.TriggerEntity
import net.interstellarai.unreminder.data.db.VariationEntity
import net.interstellarai.unreminder.data.db.WindowEntity
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.data.repository.TriggerHistoryUploadRepository
import net.interstellarai.unreminder.data.repository.TriggerRepository
import net.interstellarai.unreminder.data.repository.VariationRepository
import net.interstellarai.unreminder.domain.model.ActivityMode
import net.interstellarai.unreminder.domain.model.ActivityResolution
import net.interstellarai.unreminder.domain.model.ActivityState
import net.interstellarai.unreminder.domain.model.NotificationStyle
import net.interstellarai.unreminder.domain.model.TriggerStatus
import net.interstellarai.unreminder.service.activity.ActivityRecognitionManager
import net.interstellarai.unreminder.service.geofence.GeofenceManager
import net.interstellarai.unreminder.service.geofence.LocationReconciler
import net.interstellarai.unreminder.service.geofence.Reconciliation
import net.interstellarai.unreminder.service.trigger.TriggerPipeline
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

/**
 * Acceptance tests for the trigger-history requirement "The history uploads itself every day"
 * (spec change #600), one per scenario. The fake Worker is a MockWebServer; what it receives is
 * what the Worker would hold. They are ignored until #603 implements the upload; that change
 * removes the annotations.
 */
@RunWith(RobolectricTestRunner::class)
class TriggerHistoryUploadAcceptanceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val server = MockWebServer()
    private val clock = SettableClock(Instant.now())
    private lateinit var db: AppDatabase
    private lateinit var triggerRepository: TriggerRepository
    private lateinit var habitRepository: HabitRepository
    private lateinit var uploadRepository: TriggerHistoryUploadRepository

    @Before
    fun setUp() {
        server.start()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        triggerRepository = TriggerRepository(db.triggerDao())
        habitRepository = HabitRepository(
            db.habitDao(),
            db.habitLocationCrossRefDao(),
            db.habitWindowCrossRefDao(),
            Clock.systemDefaultZone(),
        )
        uploadRepository = TriggerHistoryUploadRepository(
            PreferenceDataStoreFactory.create { File(tmp.root, "settings.preferences_pb") }
        )
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    @Ignore("Acceptance test for #600; fails until #603 implements the upload")
    @Test
    fun `A normal day`() = runBlocking {
        val now = clock.now
        val gymId = db.locationDao().insert(LocationEntity(name = "Gym", lat = 51.5074, lng = -0.1278))
        val habitId = db.habitDao().insert(
            HabitEntity(name = "stretch", dedicationLevel = 3, dailyLimit = 4, cooldownMinutes = 90)
        )
        db.windowDao().insert(
            WindowEntity(
                name = "Mornings",
                startTime = LocalTime.of(7, 0),
                endTime = LocalTime.of(10, 0),
                daysOfWeekBitmask = 0b0010001,
            )
        )
        val outcomes = listOf(TriggerStatus.COMPLETED, TriggerStatus.DISMISSED, TriggerStatus.EXPIRED, TriggerStatus.LATER)
        val firedYesterday = outcomes.mapIndexed { i, status ->
            insertFired(habitId, now.minus(Duration.ofHours(30L - 3 * i)), status, locationId = gymId.takeIf { i == 0 })
        }

        server.enqueue(MockResponse().setBody("{}"))
        assertEquals(Result.success(), worker().doWork())

        val body = JSONObject(takeUpload())
        val uploaded = objects(body.getJSONArray("triggers")).associateBy { it.getLong("id") }
        assertEquals(firedYesterday.map { it.id }.toSet(), uploaded.keys)
        firedYesterday.forEach { row ->
            val location = "Gym".takeIf { row.locationId == gymId }
            assertCarriesEveryField(row, habit = "stretch", location = location, uploaded.getValue(row.id))
        }

        val habit = objects(body.getJSONArray("habits")).single()
        assertEquals("stretch", habit.getString("name"))
        assertEquals(3, habit.getInt("dedicationLevel"))
        assertTrue(habit.getBoolean("active"))
        assertEquals(4, habit.getInt("dailyLimit"))
        assertEquals(90, habit.getInt("cooldownMinutes"))
        val window = objects(body.getJSONArray("windows")).single()
        assertEquals("07:00", window.getString("start"))
        assertEquals("10:00", window.getString("end"))
        val days = window.getJSONArray("days")
        assertEquals(setOf("MONDAY", "FRIDAY"), List(days.length()) { days.getString(it) }.toSet())

        val workManager: WorkManager = mockk(relaxed = true)
        TriggerHistoryUploadWorker.enqueue(workManager)
        val request = slot<PeriodicWorkRequest>()
        verify { workManager.enqueueUniquePeriodicWork(TriggerHistoryUploadWorker.WORK_NAME, any(), capture(request)) }
        assertTrue("runs at least daily", request.captured.workSpec.intervalDuration <= TimeUnit.DAYS.toMillis(1))
        assertEquals(NetworkType.CONNECTED, request.captured.workSpec.constraints.requiredNetworkType)
    }

    @Ignore("Acceptance test for #600; fails until #603 implements the upload")
    @Test
    fun `Offline for three days`() = runBlocking {
        val backOnline = clock.now
        val lastOnline = backOnline.minus(Duration.ofDays(4))
        val habitId = db.habitDao().insert(HabitEntity(name = "stretch"))
        insertFired(habitId, lastOnline.minus(Duration.ofHours(2)), TriggerStatus.COMPLETED)
        clock.now = lastOnline
        server.enqueue(MockResponse().setBody("{}"))
        assertEquals(Result.success(), worker().doWork())
        takeUpload()

        val unreachable = MockWebServer().run {
            start()
            url("/").toString().trimEnd('/').also { shutdown() }
        }
        val firedOffline = (1L..3L).flatMap { day ->
            val dayEnd = lastOnline.plus(Duration.ofDays(day))
            val fired = listOf(
                insertFired(habitId, dayEnd.minus(Duration.ofHours(10)), TriggerStatus.COMPLETED).id,
                insertFired(habitId, dayEnd.minus(Duration.ofHours(4)), TriggerStatus.DISMISSED).id,
            )
            clock.now = dayEnd
            assertEquals("day $day offline", Result.retry(), worker(unreachable).doWork())
            fired
        }

        clock.now = backOnline
        server.enqueue(MockResponse().setBody("{}"))
        assertEquals(Result.success(), worker().doWork())

        val uploaded = triggers(takeUpload()).map { it.getLong("id") }.toSet()
        assertTrue("every trigger from the three offline days is sent", uploaded.containsAll(firedOffline))
    }

    @Ignore("Acceptance test for #600; fails until #603 implements the upload")
    @Test
    fun `No coordinates leave the phone`() = runBlocking {
        val gymId = db.locationDao().insert(LocationEntity(name = "Gym", lat = 51.5074, lng = -0.1278))
        val habitId = db.habitDao().insert(HabitEntity(name = "pull-ups", cooldownMinutes = 0))
        habitRepository.setLocations(habitId, setOf(gymId))
        val pipeline = pipelineAt(setOf(gymId))

        val firedIds = List(2) { i ->
            val id = db.triggerDao().insert(
                TriggerEntity(scheduledAt = Instant.now().plusSeconds(i.toLong()), source = "random_interval")
            )
            pipeline.execute(id)
            id
        }
        firedIds.forEach { id ->
            assertEquals("trigger $id fired for the Gym habit", habitId, db.triggerDao().getById(id)?.habitId)
        }

        clock.now = Instant.now()
        server.enqueue(MockResponse().setBody("{}"))
        assertEquals(Result.success(), worker().doWork())

        val body = takeUpload()
        val json = JSONObject(body)
        val triggers = triggers(body)
        assertEquals("both fired triggers are uploaded", firedIds.toSet(), triggers.map { it.getLong("id") }.toSet())
        triggers.forEach { assertEquals("Gym", it.getString("location")) }
        assertFalse("the upload has a coordinate key", hasCoordinateKey(json))
        assertFalse(body.contains("51.5074"))
        assertFalse(body.contains("-0.1278"))
    }

    @Ignore("Acceptance test for #600; fails until #603 implements the upload")
    @Test
    fun `Uploading turned off`() = runBlocking {
        val habitId = db.habitDao().insert(HabitEntity(name = "stretch"))
        insertFired(habitId, clock.now.minus(Duration.ofHours(2)), TriggerStatus.COMPLETED)
        uploadRepository.setEnabled(false)

        clock.now = clock.now.plus(Duration.ofDays(1))
        server.enqueue(MockResponse().setBody("{}"))
        assertEquals(Result.success(), worker().doWork())

        assertEquals("requests the Worker received", 0, server.requestCount)
    }

    private fun worker(workerUrl: String = server.url("/").toString().trimEnd('/')) = TriggerHistoryUploadWorker(
        app,
        mockk(relaxed = true),
        workerUrl,
        mockk { coEvery { ensureToken(any()) } returns TOKEN },
        RequestyProxyClient(
            OkHttpClient(),
            mockk { coEvery { token(any()) } returns IntegrityTokenResult.NotConfigured },
        ),
        uploadRepository,
        db.triggerDao(),
        db.habitDao(),
        db.windowDao(),
        db.locationDao(),
        clock,
    )

    /** A trigger fired at [firedAt] with every field the spec says an upload carries, as stored. */
    private suspend fun insertFired(
        habitId: Long,
        firedAt: Instant,
        outcome: TriggerStatus,
        locationId: Long? = null,
    ): TriggerEntity {
        val id = db.triggerDao().insert(
            TriggerEntity(
                habitId = habitId,
                scheduledAt = firedAt.minusSeconds(60),
                firedAt = firedAt,
                status = outcome,
                outcomeAt = firedAt.plus(Duration.ofMinutes(20)),
                generatedPrompt = "nudge at $firedAt",
                style = NotificationStyle.TEXT_ONLY,
                source = "random_interval",
                activityMode = ActivityMode.WALKING,
                dedicationLevel = 3,
                locationId = locationId,
            )
        )
        return requireNotNull(db.triggerDao().getById(id))
    }

    /** The trigger-history spec's field list for an uploaded trigger, checked against the stored [row]. */
    private fun assertCarriesEveryField(row: TriggerEntity, habit: String, location: String?, uploaded: JSONObject) {
        val what = "trigger ${row.id}"
        assertEquals(what, habit, uploaded.getString("habit"))
        assertEquals(what, row.scheduledAt, instantAt(uploaded, "scheduledAt"))
        assertEquals(what, row.firedAt, instantAt(uploaded, "firedAt"))
        assertEquals(what, row.status.name, uploaded.getString("outcome"))
        assertEquals(what, row.outcomeAt, instantAt(uploaded, "outcomeAt"))
        assertEquals(what, "timeWindow", uploaded.getString("origin"))
        assertEquals(what, location, if (uploaded.isNull("location")) null else uploaded.getString("location"))
        assertEquals(what, row.activityMode?.name, uploaded.getString("activityMode"))
        assertEquals(what, row.dedicationLevel, uploaded.getInt("dedicationLevel"))
        assertEquals(what, row.generatedPrompt, uploaded.getString("text"))
        assertEquals(what, row.style?.name, uploaded.getString("style"))
    }

    private fun instantAt(json: JSONObject, key: String): Instant = OffsetDateTime.parse(json.getString(key)).toInstant()

    /** The body of the one upload the fake Worker received, after checking it was sent as this install. */
    private fun takeUpload(): String {
        val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "nothing was uploaded" }
        assertEquals("POST", request.method)
        assertEquals("/v1/history", request.path)
        assertEquals("Bearer $TOKEN", request.getHeader("Authorization"))
        return request.body.readUtf8()
    }

    private fun triggers(body: String): List<JSONObject> = objects(JSONObject(body).getJSONArray("triggers"))

    private fun objects(array: JSONArray): List<JSONObject> = List(array.length()) { array.getJSONObject(it) }

    private fun hasCoordinateKey(node: Any?): Boolean = when (node) {
        is JSONObject -> node.keys().asSequence().any { key ->
            COORDINATE_KEY.matches(key) || hasCoordinateKey(node.get(key))
        }
        is JSONArray -> (0 until node.length()).any { hasCoordinateKey(node.get(it)) }
        else -> false
    }

    /** Fires through the real pipeline and stores, with every device-facing collaborator stubbed. */
    private fun pipelineAt(locationIds: Set<Long>): TriggerPipeline {
        val geofenceManager: GeofenceManager = mockk {
            every { currentLocationIds } returns MutableStateFlow(locationIds).asStateFlow()
        }
        val locationReconciler: LocationReconciler = mockk {
            coEvery { reconcile() } returns Reconciliation.Reconciled
        }
        val activityRecognitionManager: ActivityRecognitionManager = mockk {
            every { resolve() } returns ActivityResolution(ActivityState.Mode(ActivityMode.SITTING), null)
        }
        val variationRepository: VariationRepository = mockk {
            coEvery { pickRandomUnused(any(), any()) } answers {
                VariationEntity(
                    habitId = firstArg(),
                    text = "Ten pull-ups",
                    promptFingerprint = "fp",
                    generatedAt = Instant.now(),
                    shape = null,
                )
            }
            coEvery { needsRefill(any(), any()) } returns false
        }
        return TriggerPipeline(
            habitRepository = habitRepository,
            triggerRepository = triggerRepository,
            geofenceManager = geofenceManager,
            locationReconciler = locationReconciler,
            activityRecognitionManager = activityRecognitionManager,
            notificationHelper = mockk(relaxUnitFun = true),
            variationRepository = variationRepository,
            refillScheduler = mockk(relaxUnitFun = true),
            levelDescriptionRepository = mockk(relaxed = true),
            widgetRefresher = mockk(relaxUnitFun = true),
        )
    }

    /** Days pass on this clock without the test waiting for them. */
    private class SettableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
    }

    private companion object {
        const val TOKEN = "ur1_0123456789abcdef_ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
        val COORDINATE_KEY = Regex("lat|lng|lon|latitude|longitude", RegexOption.IGNORE_CASE)
    }
}
