/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.StemEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.StemGestureHistory
import me.kavishdevar.librepods.core.bluetooth.aacp.StemTelemetry
import me.kavishdevar.librepods.core.bluetooth.aacp.StemTestState
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class StemGestureHistoryTest {
    @get:Rule val compose = createComposeRule()

    private fun label(id: Int, vararg args: Any) =
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(id, *args))

    @Test fun inspectorShowsLatestThenExpandsWithoutRunningAnyStemAction() {
        val sample = mutableStateOf(StemTelemetry(location = 2))
        val state = mutableStateOf(StemTestState.ENABLED)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemReadings(sample.value, state.value, { error("unexpected start") }, { error("unexpected stop") })
            }
        }
        label(R.string.stem_events_waiting).assertIsDisplayed()
        compose.runOnIdle {
            sample.value = sample.value.copy(count = 4, gestures = StemGestureHistory(
                listOf(StemEvent(0, 5), StemEvent(2, 0), StemEvent(0, 3), StemEvent(1, 0)), 1, 1, 2))
            state.value = StemTestState.COMPLETE
        }
        label(R.string.stem_events_counts, 1, 1, 2).assertIsDisplayed()
        label(R.string.stem_events_down).assertDoesNotExist()
        label(R.string.stem_events_swipe_up).assertIsDisplayed().performClick()
        label(R.string.stem_events_down).assertIsDisplayed()
        label(R.string.press_and_hold).assertIsDisplayed()
        label(R.string.stem_events_codes, 0, 5).assertIsDisplayed()
        label(R.string.stem_events_recent).performClick()
        label(R.string.stem_events_down).assertDoesNotExist()
        compose.runOnIdle { sample.value = StemTelemetry(location = 1, primaryGeneration = 2L) }
        label(R.string.stem_events_title).assertDoesNotExist()
    }
}
