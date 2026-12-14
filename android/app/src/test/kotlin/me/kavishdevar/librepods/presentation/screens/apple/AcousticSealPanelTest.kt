/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.EarTipFit
import me.kavishdevar.librepods.presentation.components.apple.HearingCheckPage
import me.kavishdevar.librepods.presentation.components.apple.hearingCheckPage
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.utils.EarTipFitPlayer.Outcome
import me.kavishdevar.librepods.utils.MediaController
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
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
class AcousticSealPanelTest {
    @get:Rule val compose = createComposeRule()
    private val ear = EarTipFit.Ear(-3f, 0f, 0f)
    private val mixed = EarTipFit.Result(ear, ear.copy(seal = -0.5f))

    @Test fun sensorChecksArePrivateAndDoNotDependOnTheFitSound() {
        assertNull(hearingCheckPage(36, fitSound = false, privateBench = false))
        assertEquals(HearingCheckPage.SENSORS, hearingCheckPage(36, fitSound = false, privateBench = true))
        for (privateBench in listOf(false, true)) {
            assertEquals(HearingCheckPage.FIT, hearingCheckPage(36, fitSound = true, privateBench = privateBench))
            for (fitSound in listOf(false, true)) assertNull(hearingCheckPage(35, fitSound, privateBench))
        }
    }

    @Test fun onlySuccessfulConfidentMeasurementsProduceVerdicts() {
        assertEquals(SealView.Measured(EarTipFit.Standalone(true, false)), sealView(Outcome.COMPLETE, mixed))
        assertEquals(SealView.Notice(R.string.seal_inconclusive),
            sealView(Outcome.COMPLETE, mixed.copy(right = ear.copy(confidence = -3.1f))))
        for (outcome in Outcome.entries.filterNot { it == Outcome.COMPLETE })
            assertTrue(sealView(outcome, mixed) is SealView.Notice)
        assertTrue(sealView(Outcome.COMPLETE, null) is SealView.Notice)
    }

    @Test fun apple() = exercise(DesignSystem.Apple)
    @Test fun material() = exercise(DesignSystem.Material)

    @Test fun volumeRepairCannotOverlapTheCheck() = runBlocking {
        assertTrue(MediaController.withIdleMediaVolume {})
        assertEquals(42, MediaController.withFitVolume {
            assertFalse(MediaController.withIdleMediaVolume { fail("unexpected repair") })
            assertNull(MediaController.withFitVolume { 0 })
            42
        })
        assertTrue(MediaController.withIdleMediaVolume {})
    }

    @Test fun errorsGiveSpecificVolumeAdvice() {
        assertEquals(SealView.Notice(R.string.seal_muted), sealView(Outcome.MUTED, null))
        assertEquals(SealView.Notice(R.string.seal_changed), sealView(Outcome.CHANGED, null))
        assertEquals(SealView.Notice(R.string.seal_restore_failed), sealView(Outcome.RESTORE_FAILED, mixed))
    }

    private fun exercise(design: DesignSystem) {
        val state = mutableStateOf<SealView>(SealView.Ready)
        val blocked = mutableStateOf<Int?>(R.string.seal_wear)
        val diagnostic = mutableStateOf(false)
        var plays = 0
        var stops = 0
        var panelMounts = 0
        fun label(id: Int) = compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(id))
        compose.setContent {
            LibrePodsTheme(designSystem = design) {
                AcousticSealPanel(state.value, blocked.value, { plays++ }, { stops++ },
                    diagnosticActive = diagnostic.value) {
                    DisposableEffect(Unit) {
                        panelMounts++
                        onDispose {}
                    }
                    if (diagnostic.value) androidx.compose.material3.Text("Measuring levels")
                }
            }
        }
        label(R.string.seal_start).assertIsNotEnabled()
        diagnostic.value = true
        label(R.string.seal_start).assertDoesNotExist()
        label(R.string.seal_wear).assertDoesNotExist()
        compose.onNodeWithText("Measuring levels").assertIsDisplayed()
        diagnostic.value = false
        blocked.value = null
        label(R.string.seal_start).assertIsEnabled()
        assertEquals("Sensor controls must survive the change of layout", 1, panelMounts)
        assertEquals(0, plays)
        label(R.string.seal_start).performClick()
        state.value = SealView.Preparing
        label(R.string.seal_start).assertDoesNotExist()
        label(R.string.seal_stop).performClick()
        state.value = SealView.Playing
        label(R.string.seal_stop).assertIsDisplayed()
        state.value = sealView(Outcome.COMPLETE, mixed)
        label(R.string.seal_good).assertIsDisplayed()
        label(R.string.seal_adjust).assertIsDisplayed()
        label(R.string.seal_retry).assertIsDisplayed()
        state.value = SealView.Notice(R.string.seal_inconclusive)
        label(R.string.seal_good).assertDoesNotExist()
        label(R.string.seal_adjust).assertDoesNotExist()
        assertEquals(1, plays)
        assertEquals(1, stops)
    }
}
