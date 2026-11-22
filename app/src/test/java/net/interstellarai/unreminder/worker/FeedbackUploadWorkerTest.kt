package net.interstellarai.unreminder.worker

import android.content.Context
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import net.interstellarai.unreminder.data.db.PendingFeedbackEntity
import net.interstellarai.unreminder.data.repository.FeedbackRepository
import net.interstellarai.unreminder.service.github.GitHubApiService
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.Instant

class FeedbackUploadWorkerTest {

    private val mockContext: Context = mockk(relaxed = true)
    private val mockWorkerParams: WorkerParameters = mockk(relaxed = true)
    private val mockRepository: FeedbackRepository = mockk(relaxUnitFun = true)
    private val mockGitHubApiService: GitHubApiService = mockk()

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var worker: FeedbackUploadWorker

    @Before fun setup() {
        worker = FeedbackUploadWorker(
            mockContext,
            mockWorkerParams,
            mockRepository,
            mockGitHubApiService
        )
    }

    @Test fun `doWork returns success when queue is empty`() = runTest {
        coEvery { mockRepository.getPending() } returns emptyList()

        val result = worker.doWork()

        assertEquals(Result.success(), result)
    }

    @Test fun `doWork submits queued item and deletes on success`() = runTest {
        val screenshot = tempFolder.newFile("screenshot.png")
        val item = PendingFeedbackEntity(
            id = 1L,
            screenshotPath = screenshot.absolutePath,
            description = "test feedback",
            queuedAt = Instant.now()
        )
        coEvery { mockRepository.getPending() } returns listOf(item)
        coEvery { mockGitHubApiService.submit(any(), any(), any()) } just Runs

        val result = worker.doWork()

        assertEquals(Result.success(), result)
        coVerify(exactly = 1) { mockGitHubApiService.submit(any(), any(), any()) }
        coVerify(exactly = 1) { mockRepository.deleteById(1L) }
        assertFalse(screenshot.exists())
    }

    @Test fun `doWork returns retry on IOException and keeps the item for the next attempt`() = runTest {
        val screenshot = tempFolder.newFile("screenshot.png")
        val item = PendingFeedbackEntity(
            id = 2L,
            screenshotPath = screenshot.absolutePath,
            description = "crash report",
            queuedAt = Instant.now()
        )
        coEvery { mockRepository.getPending() } returns listOf(item)
        coEvery { mockGitHubApiService.submit(any(), any(), any()) } throws IOException("network unreachable")

        val result = worker.doWork()

        assertEquals(Result.retry(), result)
        coVerify(exactly = 0) { mockRepository.deleteById(any()) }
        assertTrue(screenshot.exists())
    }

    @Test fun `doWork returns failure on non-transient exception and discards the item`() = runTest {
        val screenshot = tempFolder.newFile("screenshot.png")
        val item = PendingFeedbackEntity(
            id = 3L,
            screenshotPath = screenshot.absolutePath,
            description = "weird failure",
            queuedAt = Instant.now()
        )
        coEvery { mockRepository.getPending() } returns listOf(item)
        coEvery { mockGitHubApiService.submit(any(), any(), any()) } throws RuntimeException("400 bad request")

        val result = worker.doWork()

        assertEquals(Result.failure(), result)
        coVerify(exactly = 1) { mockRepository.deleteById(3L) }
        assertFalse(screenshot.exists())
    }

    @Test fun `doWork keeps the screenshot when discarding the row fails`() = runTest {
        val screenshot = tempFolder.newFile("screenshot.png")
        val item = PendingFeedbackEntity(
            id = 4L,
            screenshotPath = screenshot.absolutePath,
            description = "disk full",
            queuedAt = Instant.now()
        )
        coEvery { mockRepository.getPending() } returns listOf(item)
        coEvery { mockGitHubApiService.submit(any(), any(), any()) } throws RuntimeException("400 bad request")
        coEvery { mockRepository.deleteById(4L) } throws IllegalStateException("database is locked")

        val result = worker.doWork()

        assertEquals(Result.failure(), result)
        assertTrue(screenshot.exists())
    }

    @Test fun `doWork still succeeds and keeps the screenshot when discarding an uploaded row fails`() = runTest {
        val screenshot = tempFolder.newFile("screenshot.png")
        val item = PendingFeedbackEntity(
            id = 5L,
            screenshotPath = screenshot.absolutePath,
            description = "uploaded",
            queuedAt = Instant.now()
        )
        coEvery { mockRepository.getPending() } returns listOf(item)
        coEvery { mockGitHubApiService.submit(any(), any(), any()) } just Runs
        coEvery { mockRepository.deleteById(5L) } throws IllegalStateException("database is locked")

        val result = worker.doWork()

        assertEquals(Result.success(), result)
        coVerify(exactly = 1) { mockRepository.deleteById(5L) }
        assertTrue(screenshot.exists())
    }

    @Test fun `doWork propagates cancellation while discarding the row`() {
        val screenshot = tempFolder.newFile("screenshot.png")
        val item = PendingFeedbackEntity(
            id = 6L,
            screenshotPath = screenshot.absolutePath,
            description = "cancelled",
            queuedAt = Instant.now()
        )
        coEvery { mockRepository.getPending() } returns listOf(item)
        coEvery { mockGitHubApiService.submit(any(), any(), any()) } just Runs
        coEvery { mockRepository.deleteById(6L) } throws CancellationException("worker stopped")

        assertThrows(CancellationException::class.java) { runBlocking { worker.doWork() } }
        assertTrue(screenshot.exists())
    }

    @Test fun `WORK_NAME constant is defined`() {
        assertEquals("feedback_upload", FeedbackUploadWorker.WORK_NAME)
    }
}
