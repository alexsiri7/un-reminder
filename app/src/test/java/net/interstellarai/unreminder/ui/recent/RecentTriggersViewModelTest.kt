package net.interstellarai.unreminder.ui.recent

import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.sentry.ScopeCallback
import io.sentry.Sentry
import io.sentry.protocol.SentryId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import net.interstellarai.unreminder.data.export.TriggerHistoryExporter
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.data.repository.TriggerRepository
import net.interstellarai.unreminder.domain.model.ActivityMode
import net.interstellarai.unreminder.domain.model.ActivityResolution
import net.interstellarai.unreminder.domain.model.ActivityState
import net.interstellarai.unreminder.service.activity.ActivityObservation
import net.interstellarai.unreminder.service.activity.ActivityRecognitionManager
import net.interstellarai.unreminder.worker.RandomIntervalWorker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.Duration
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RecentTriggersViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val triggerRepository: TriggerRepository = mockk()
    private val habitRepository: HabitRepository = mockk()
    private val workManager: WorkManager = mockk()
    private val activityRecognitionManager: ActivityRecognitionManager = mockk()
    private val workInfos = MutableStateFlow<List<WorkInfo>>(emptyList())
    private val lastObservation = MutableStateFlow<ActivityObservation?>(null)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        every { triggerRepository.getRecentTriggers(20) } returns flowOf(emptyList())
        every { habitRepository.getAll() } returns flowOf(emptyList())
        every {
            workManager.getWorkInfosForUniqueWorkFlow(RandomIntervalWorker.WORK_NAME)
        } returns workInfos
        every { activityRecognitionManager.lastObservation } returns lastObservation
        every { activityRecognitionManager.resolve() } returns
            ActivityResolution(ActivityState.Mode(ActivityMode.SITTING), null)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildViewModel(historyExporter: TriggerHistoryExporter = mockk()) =
        RecentTriggersViewModel(triggerRepository, habitRepository, workManager, activityRecognitionManager, historyExporter)

    private fun mockInfo(state: WorkInfo.State, nextMillis: Long): WorkInfo = mockk {
        every { this@mockk.state } returns state
        every { this@mockk.nextScheduleTimeMillis } returns nextMillis
    }

    @Test
    fun `a failed history export yields no intent instead of throwing`() = runTest(testDispatcher) {
        mockkStatic(Sentry::class)
        every { Sentry.captureException(any(), any<ScopeCallback>()) } returns SentryId.EMPTY_ID
        val exporter: TriggerHistoryExporter = mockk { coEvery { export() } throws IOException("disk full") }

        assertNull(buildViewModel(exporter).exportHistory())

        unmockkStatic(Sentry::class)
    }

    @Test
    fun `empty WorkInfo list maps to NotScheduled`() = runTest(testDispatcher) {
        workInfos.value = emptyList()
        val vm = buildViewModel()
        backgroundScope.launch { vm.nextTrigger.collect {} }
        advanceUntilIdle()
        assertEquals(NextTriggerState.NotScheduled, vm.nextTrigger.value)
    }

    @Test
    fun `ENQUEUED with finite next millis maps to Scheduled`() = runTest(testDispatcher) {
        val millis = 1_700_000_000_000L
        workInfos.value = listOf(mockInfo(WorkInfo.State.ENQUEUED, millis))
        val vm = buildViewModel()
        backgroundScope.launch { vm.nextTrigger.collect {} }
        advanceUntilIdle()
        assertEquals(
            NextTriggerState.Scheduled(Instant.ofEpochMilli(millis)),
            vm.nextTrigger.value,
        )
    }

    @Test
    fun `ENQUEUED with Long MAX_VALUE next millis maps to NotScheduled`() = runTest(testDispatcher) {
        workInfos.value = listOf(mockInfo(WorkInfo.State.ENQUEUED, Long.MAX_VALUE))
        val vm = buildViewModel()
        backgroundScope.launch { vm.nextTrigger.collect {} }
        advanceUntilIdle()
        assertEquals(NextTriggerState.NotScheduled, vm.nextTrigger.value)
    }

    @Test
    fun `RUNNING-only list maps to NotScheduled`() = runTest(testDispatcher) {
        workInfos.value = listOf(mockInfo(WorkInfo.State.RUNNING, Long.MAX_VALUE))
        val vm = buildViewModel()
        backgroundScope.launch { vm.nextTrigger.collect {} }
        advanceUntilIdle()
        assertEquals(NextTriggerState.NotScheduled, vm.nextTrigger.value)
    }

    @Test
    fun `mixed CANCELLED and ENQUEUED reads the ENQUEUED one`() = runTest(testDispatcher) {
        val millis = 1_700_000_500_000L
        workInfos.value = listOf(
            mockInfo(WorkInfo.State.CANCELLED, Long.MAX_VALUE),
            mockInfo(WorkInfo.State.ENQUEUED, millis),
        )
        val vm = buildViewModel()
        backgroundScope.launch { vm.nextTrigger.collect {} }
        advanceUntilIdle()
        assertEquals(
            NextTriggerState.Scheduled(Instant.ofEpochMilli(millis)),
            vm.nextTrigger.value,
        )
    }

    @Test
    fun `nextTrigger re-emits when WorkManager flow updates`() = runTest(testDispatcher) {
        workInfos.value = emptyList()
        val vm = buildViewModel()
        backgroundScope.launch { vm.nextTrigger.collect {} }
        advanceUntilIdle()
        assertEquals(NextTriggerState.NotScheduled, vm.nextTrigger.value)

        val millis = 1_700_000_000_000L
        workInfos.value = listOf(mockInfo(WorkInfo.State.ENQUEUED, millis))
        advanceUntilIdle()

        assertEquals(
            NextTriggerState.Scheduled(Instant.ofEpochMilli(millis)),
            vm.nextTrigger.value,
        )

        workInfos.value = emptyList()
        advanceUntilIdle()

        assertEquals(NextTriggerState.NotScheduled, vm.nextTrigger.value)
    }

    @Test
    fun `activity readout re-resolves when a transition lands`() = runTest(testDispatcher) {
        val vm = buildViewModel()
        backgroundScope.launch { vm.activity.collect {} }
        advanceUntilIdle()
        assertEquals(ActivityState.Mode(ActivityMode.SITTING), vm.activity.value.state)

        every { activityRecognitionManager.resolve() } returns
            ActivityResolution(ActivityState.Cycling, Duration.ofSeconds(5))
        lastObservation.value = ActivityObservation(activityType = 1, at = Instant.EPOCH)
        advanceUntilIdle()

        assertEquals(ActivityResolution(ActivityState.Cycling, Duration.ofSeconds(5)), vm.activity.value)
    }
}
