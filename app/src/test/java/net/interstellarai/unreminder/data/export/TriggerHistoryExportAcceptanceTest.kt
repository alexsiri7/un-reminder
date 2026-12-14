package net.interstellarai.unreminder.data.export

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import net.interstellarai.unreminder.data.db.AppDatabase
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.LocationEntity
import net.interstellarai.unreminder.data.db.TriggerEntity
import net.interstellarai.unreminder.data.db.VariationEntity
import net.interstellarai.unreminder.data.db.WindowEntity
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.data.repository.TriggerRepository
import net.interstellarai.unreminder.data.repository.VariationRepository
import net.interstellarai.unreminder.domain.model.ActivityMode
import net.interstellarai.unreminder.domain.model.ActivityResolution
import net.interstellarai.unreminder.domain.model.ActivityState
import net.interstellarai.unreminder.domain.model.TriggerStatus
import net.interstellarai.unreminder.service.activity.ActivityObservation
import net.interstellarai.unreminder.service.activity.ActivityRecognitionManager
import net.interstellarai.unreminder.service.geofence.GeofenceManager
import net.interstellarai.unreminder.service.geofence.LocationReconciler
import net.interstellarai.unreminder.service.geofence.Reconciliation
import net.interstellarai.unreminder.service.trigger.TriggerPipeline
import net.interstellarai.unreminder.ui.recent.RecentTriggersScreen
import net.interstellarai.unreminder.ui.recent.RecentTriggersViewModel
import net.interstellarai.unreminder.ui.theme.UnReminderTheme
import net.interstellarai.unreminder.worker.RandomIntervalWorker
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Clock
import java.time.Instant
import java.time.LocalTime

/**
 * Acceptance tests for the trigger-history requirement "The full history can be exported"
 * (spec change #591), one per scenario.
 */
@RunWith(RobolectricTestRunner::class)
class TriggerHistoryExportAcceptanceTest {

    @get:Rule
    val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var triggerRepository: TriggerRepository
    private lateinit var habitRepository: HabitRepository
    private lateinit var exporter: TriggerHistoryExporter

    @Before
    fun setUp() {
        forgetFileProviderRoots()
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
        exporter = TriggerHistoryExporter(
            app, db.triggerDao(), db.habitDao(), db.windowDao(), db.locationDao()
        )
    }

    @After
    fun tearDown() { db.close() }

    @Test
    fun `Exporting a long history`() {
        val outcomes = listOf(
            TriggerStatus.COMPLETED, TriggerStatus.OPENED, TriggerStatus.LATER,
            TriggerStatus.DISMISSED, TriggerStatus.EXPIRED, TriggerStatus.FIRED,
        )
        val start = Instant.parse("2026-01-01T08:00:00Z")
        val seeded = runBlocking {
            val habitId = db.habitDao().insert(HabitEntity(name = "stretch"))
            (0 until 500).associate { i ->
                val at = start.plusSeconds(i * 3_600L)
                val status = outcomes[i % outcomes.size]
                db.triggerDao().insert(
                    TriggerEntity(
                        habitId = habitId,
                        scheduledAt = at,
                        firedAt = at.plusSeconds(60),
                        status = status,
                        generatedPrompt = "nudge $i",
                    )
                )
                "nudge $i" to status.name
            }
        }
        val workManager: WorkManager = mockk {
            every { getWorkInfosForUniqueWorkFlow(RandomIntervalWorker.WORK_NAME) } returns flowOf(emptyList())
        }
        val activityRecognitionManager: ActivityRecognitionManager = mockk {
            every { lastObservation } returns MutableStateFlow<ActivityObservation?>(null)
            every { resolve() } returns ActivityResolution(ActivityState.Mode(ActivityMode.SITTING), null)
        }
        val vm = RecentTriggersViewModel(
            triggerRepository, habitRepository, workManager, activityRecognitionManager, exporter
        )

        compose.setContent { UnReminderTheme { RecentTriggersScreen(viewModel = vm) } }
        compose.onNodeWithContentDescription("Export history").performClick()
        compose.waitUntil(10_000) { shadowOf(app).peekNextStartedActivity() != null }

        val triggers = exportedJson(shadowOf(app).nextStartedActivity).getJSONArray("triggers")
        assertEquals(500, triggers.length())
        val exported = objects(triggers).associate { it.getString("text") to it.getString("outcome") }
        assertEquals(seeded, exported)
    }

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

        val (text, json) = exportedFile(exporter.export())
        val triggers = json.getJSONArray("triggers")
        assertEquals("both fired triggers are exported", firedIds.size, triggers.length())
        objects(triggers).forEach { assertEquals("Gym", it.getString("location")) }
        assertFalse("the export has a coordinate key", hasCoordinateKey(json))
        assertFalse(text.contains("51.5074"))
        assertFalse(text.contains("-0.1278"))
    }

    @Test
    fun `Nothing recorded yet`() = runBlocking {
        db.habitDao().insert(HabitEntity(name = "read"))
        db.habitDao().insert(HabitEntity(name = "journal", active = false))
        db.windowDao().insert(
            WindowEntity(startTime = LocalTime.of(8, 0), endTime = LocalTime.of(10, 0), daysOfWeekBitmask = 0b1111111)
        )
        db.windowDao().insert(
            WindowEntity(startTime = LocalTime.of(18, 0), endTime = LocalTime.of(21, 0), daysOfWeekBitmask = 0b0011111)
        )

        val (_, json) = exportedFile(exporter.export())

        assertEquals(0, json.getJSONArray("triggers").length())
        assertEquals(
            setOf("read", "journal"),
            objects(json.getJSONArray("habits")).map { it.getString("name") }.toSet(),
        )
        assertEquals(2, json.getJSONArray("windows").length())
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

    /**
     * FileProvider caches its roots per authority in a static map, while Robolectric gives each
     * test its own cache dir; without this every test after the first resolves the stale one.
     */
    private fun forgetFileProviderRoots() {
        val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (cache.get(null) as MutableMap<*, *>).clear()
    }

    private fun exportedJson(intent: Intent): JSONObject = exportedFile(intent).second

    /** The one JSON file a share intent (or a chooser wrapping one) carries, as text and parsed. */
    private fun exportedFile(intent: Intent): Pair<String, JSONObject> {
        val send = if (intent.action == Intent.ACTION_CHOOSER) {
            requireNotNull(intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        } else {
            intent
        }
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("application/json", send.type)
        val uri = requireNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        val text = requireNotNull(app.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
        return text to JSONObject(text)
    }

    private fun objects(array: JSONArray): List<JSONObject> = List(array.length()) { array.getJSONObject(it) }

    private fun hasCoordinateKey(node: Any?): Boolean = when (node) {
        is JSONObject -> node.keys().asSequence().any { key ->
            COORDINATE_KEY.matches(key) || hasCoordinateKey(node.get(key))
        }
        is JSONArray -> (0 until node.length()).any { hasCoordinateKey(node.get(it)) }
        else -> false
    }

    private companion object {
        val COORDINATE_KEY = Regex("lat|lng|lon|latitude|longitude", RegexOption.IGNORE_CASE)
    }
}
