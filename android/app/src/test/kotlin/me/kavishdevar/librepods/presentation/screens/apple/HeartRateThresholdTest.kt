package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w448dp-h998dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HeartRateThresholdTest {
    @get:Rule val compose = createComposeRule()
    @Test fun appleCommitsOnlyFinishedEdits() = checkThreshold(DesignSystem.Apple)
    @Test fun materialCommitsOnlyFinishedEdits() = checkThreshold(DesignSystem.Material)

    private fun checkThreshold(design: DesignSystem) {
        val settings = AppleUiState().settings.copy(hrmAlertThreshold = 130)
        val edits = mutableListOf<Int>()
        val open = mutableStateOf(true)
        compose.setContent { LibrePodsTheme(designSystem = design) {
            if (open.value) HeartRateScreen(AppleUiState(settings = settings), null, startHr = {}, stopHr = {},
                setHrRange = {}, updateSettings = { edits += it(settings).hrmAlertThreshold })
        } }
        compose.mainClock.advanceTimeBy(1100)
        compose.waitForIdle()
        assertEquals(emptyList<Int>(), edits)
        val slider = compose.onNodeWithTag("styled-slider")
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(149.8f) }
        compose.onNodeWithText("150 bpm").assertExists()
        assertEquals(listOf(150), edits)
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(175f) }
        compose.runOnIdle { open.value = false }
        compose.waitForIdle()
        assertEquals(listOf(150, 175), edits)
    }
}
