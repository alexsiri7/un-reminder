package net.interstellarai.unreminder.ui.settings

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.work.WorkManager
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import net.interstellarai.unreminder.data.repository.GenerationFailure
import net.interstellarai.unreminder.data.repository.GenerationFailureRepository
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.data.repository.SelfRegistration
import net.interstellarai.unreminder.data.repository.WorkerTokenRepository
import net.interstellarai.unreminder.service.worker.RefillScheduler
import net.interstellarai.unreminder.service.worker.WorkerRegistrar
import net.interstellarai.unreminder.ui.theme.UnReminderTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CloudSettingsScreenComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private val storedToken = MutableStateFlow("")
    private val storedRegistration = MutableStateFlow<SelfRegistration?>(null)
    private val mockWorkerTokenRepository: WorkerTokenRepository = mockk {
        every { token } returns storedToken
        every { selfRegistration } returns storedRegistration
        coEvery { setToken(any()) } just Runs
    }
    private val mockGenerationFailureRepository: GenerationFailureRepository = mockk {
        every { failure } returns MutableStateFlow<GenerationFailure?>(null)
    }

    private fun showScreen() {
        val vm = CloudSettingsViewModel(
            mockk<RefillScheduler>(),
            mockk<HabitRepository>(),
            mockk<WorkManager>(),
            mockWorkerTokenRepository,
            mockGenerationFailureRepository,
            mockk<WorkerRegistrar>(),
        )
        compose.setContent {
            UnReminderTheme {
                CloudSettingsScreen(onNavigateBack = {}, viewModel = vm)
            }
        }
        compose.waitForIdle()
    }

    private fun expandAdvanced() {
        compose.onNodeWithText("advanced ▸").performClick()
    }

    @Test
    fun `the advanced section starts collapsed and expands on tap`() {
        showScreen()

        compose.onAllNodesWithText("paste token").assertCountEquals(0)

        compose.onNodeWithText("advanced ▸").performClick()

        compose.onNodeWithText("advanced ▾").assertIsDisplayed()
        compose.onNodeWithText("paste token").assertIsDisplayed()
    }

    @Test
    fun `the paste field is masked`() {
        showScreen()
        expandAdvanced()

        compose.onNode(hasSetTextAction()).performTextInput("ur1_0123456789abcdef_" + "a".repeat(64))

        compose.onNode(hasSetTextAction())
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
    }

    @Test
    fun `save token is disabled until something is pasted`() {
        showScreen()
        expandAdvanced()

        compose.onNodeWithText("save token").assertIsNotEnabled()
        compose.onNodeWithText("save token").performClick()
        coVerify(exactly = 0) { mockWorkerTokenRepository.setToken(any()) }

        compose.onNode(hasSetTextAction()).performTextInput("x")

        compose.onNodeWithText("save token").assertIsEnabled()
    }

    @Test
    fun `a malformed paste shows the format error and saves nothing`() {
        showScreen()
        expandAdvanced()

        compose.onNode(hasSetTextAction()).performTextInput("not-a-token")
        compose.onNodeWithText("save token").performClick()
        compose.waitForIdle()

        compose.onNodeWithText(CloudSettingsViewModel.TOKEN_FORMAT_ERROR).assertIsDisplayed()
        coVerify(exactly = 0) { mockWorkerTokenRepository.setToken(any()) }
    }
}
