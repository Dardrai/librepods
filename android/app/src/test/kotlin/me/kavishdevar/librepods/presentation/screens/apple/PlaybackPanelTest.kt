/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningKind
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningMark
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningSenderEvidence
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningSession
import me.kavishdevar.librepods.core.bluetooth.aacp.MticDiagnosticsArchive
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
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
@Config(sdk = [33], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackPanelTest {
    @get:Rule val compose = createComposeRule()
    private fun label(id: Int, vararg args: Any) =
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(id, *args))

    @Test fun openingPlaybackNeverEnablesCaptureAndReportsAreAvailableWhenOff() {
        val archive = MticDiagnosticsArchive()
        var opened = false
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) { PlaybackPanel(archive) { opened = true } }
        }
        label(R.string.watch_intro).assertIsDisplayed()
        label(R.string.watch_details).performClick()
        assertTrue(opened)
        assertFalse(archive.isEnabled)
        compose.runOnIdle { archive.setEnabled(true) }
        label(R.string.watch_waiting).assertIsDisplayed()
        label(R.string.watch_hitch).assertDoesNotExist()
        compose.runOnIdle { archive.setEnabled(false) }
        label(R.string.watch_intro).assertIsDisplayed()
    }

    @Test fun buttonsFollowTheRunAndStopAcceptingMarksOnStop() {
        val session = mutableStateOf(ListeningSession(3, 5, 2, 1_000, 500))
        val last = mutableStateOf<ListeningMark?>(null)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                PlaybackMarker(session.value, last.value) { id, kind ->
                    last.value = ListeningMark(id, kind, 2_500, 2_000, 1_500, ListeningSenderEvidence(23_000, 200, 1, 900))
                }
            }
        }
        label(R.string.watch_silence).assertIsDisplayed()
        label(R.string.watch_distortion).performClick()
        assertEquals(3L, last.value?.listeningId)
        assertEquals(ListeningKind.DISTORTION, last.value?.kind)
        label(R.string.watch_gap, 23.0, 0.2).assertIsDisplayed()
        label(R.string.watch_expired, 1, 900).assertIsDisplayed()
        label(R.string.watch_clean).assertIsNotEnabled()
        compose.runOnIdle { session.value = session.value.copy(stoppedAtMillis = 3_000) }
        label(R.string.watch_stopped).assertIsDisplayed()
        label(R.string.watch_hitch).assertDoesNotExist()
        compose.runOnIdle { session.value = ListeningSession(4, 5, 2, 3_500, 3_000) }
        label(R.string.watch_clean).performClick()
        assertEquals(4L, last.value?.listeningId)
        assertEquals(ListeningKind.CLEAN, last.value?.kind)
    }
}
