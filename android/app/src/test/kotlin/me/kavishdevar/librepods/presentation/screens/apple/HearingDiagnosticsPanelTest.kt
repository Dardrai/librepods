/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.att.types.EarFaultHistory
import me.kavishdevar.librepods.core.bluetooth.att.types.HearingDiagnosticHistory
import me.kavishdevar.librepods.core.bluetooth.att.types.parseSavedHearingDiagnostics
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class HearingDiagnosticsPanelTest {
    @get:Rule val compose = createComposeRule()

    @Test fun apple() = exercise(DesignSystem.Apple)
    @Test fun material() = exercise(DesignSystem.Material)

    @Test fun savedResultsShowOnlyTheReportedLayoutWithoutCalibrationEstimates() {
        val state = mutableStateOf<DiagnosticView>(DiagnosticView.Idle)
        val data = ByteArray(71).apply {
            this[0] = 8
            this[1] = 1
            this[18] = 2
            this[27] = 44
        }
        fun saved(product: Int) = requireNotNull(parseSavedHearingDiagnostics(data, product)).let {
            DiagnosticView.Stored(it.left, it.right)
        }
        val context = RuntimeEnvironment.getApplication()
        fun label(id: Int) = compose.onNodeWithText(context.getString(id), substring = true)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Material) {
                HearingDiagnosticsPanel(state.value, savedOnly = true) { state.value = saved(0x2024) }
            }
        }
        label(R.string.vent_detail).assertDoesNotExist()
        label(R.string.vent_read).performClick()
        label(R.string.saved_diagnostics_speaker).assertIsDisplayed()
        label(R.string.saved_diagnostics_incomplete).assertIsDisplayed()
        state.value = saved(0x201b)
        label(R.string.saved_diagnostics_speaker).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.saved_diagnostics_anc, "44 · 0 · 0")).assertIsDisplayed()
        label(R.string.vent_normal).assertDoesNotExist()
    }

    private fun exercise(design: DesignSystem) {
        val state = mutableStateOf<DiagnosticView>(DiagnosticView.Idle)
        var requests = 0
        fun label(id: Int) = compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(id), substring = true)
        compose.setContent {
            LibrePodsTheme(designSystem = design) {
                HearingDiagnosticsPanel(state.value) {
                    requests++
                    state.value = DiagnosticView.Busy
                }
            }
        }
        label(R.string.vent_read).assertIsDisplayed()
        assertEquals(0, requests)
        label(R.string.vent_read).performClick()
        label(R.string.vent_busy).assertIsDisplayed()
        label(R.string.vent_read).assertDoesNotExist()
        val ear = EarFaultHistory(1, List(8) { 0 })
        state.value = DiagnosticView.Result(HearingDiagnosticHistory(1, ear, EarFaultHistory(1, List(8) { if (it == 3) 1 else 0 })))
        label(R.string.vent_right).assertIsDisplayed()
        label(R.string.vent_retest).assertIsDisplayed()
        state.value = DiagnosticView.Invalid(0, 1)
        label(R.string.vent_invalid).assertIsDisplayed()
        label(R.string.vent_right).assertDoesNotExist()
        assertEquals(1, requests)
    }
}
