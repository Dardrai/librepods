/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.presentation.components.apple.audioSettingsSection
import me.kavishdevar.librepods.presentation.components.primitives.styledListSection
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.utils.NativeGameModeController.Issue
import me.kavishdevar.librepods.utils.NativeGameModeController.State
import me.kavishdevar.librepods.utils.NativeGameModePolicy
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeGameModeControlsTest {
    @get:Rule val compose = createComposeRule()
    private fun controls(dark: Boolean) {
        val visible = mutableStateOf(false)
        val available = mutableStateOf(false)
        val checked = mutableStateOf(false)
        val changes = mutableListOf<Boolean>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple, darkTheme = dark) {
                val audio = audioSettingsSection(false, false, false, false, false, {}, false, {}, false, {}, {},
                    gameModeVisible = visible.value, gameModeEnabled = available.value,
                    gameModeChecked = checked.value, gameModeDescription = "Waiting for audio",
                    onGameModeChanged = { changes.add(it); checked.value = it })
                LazyColumn { audio?.let { styledListSection(it) } }
            }
        }
        compose.onNodeWithText("Game Mode").assertDoesNotExist()
        compose.runOnIdle { visible.value = true; available.value = true }
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithText("Game Mode").performClick()
        compose.onNode(isToggleable()).assertIsOn()
        compose.runOnIdle { available.value = false }
        // Off remains available if the route disappears during a requested transition.
        compose.onNodeWithText("Game Mode").assertIsEnabled().performClick()
        compose.onNode(isToggleable()).assertIsOff()
        compose.runOnIdle { assertEquals(listOf(true, false), changes) }
    }

    @Test fun lightThemePreservesGuardedOffAction() = controls(false)
    @Test fun darkThemePreservesGuardedOffAction() = controls(true)

    @Test fun appleThemeShowsAndCommitsTheReceiverTarget() {
        assumeFalse(BuildConfig.GAME_RECEIVER_TARGET_LOCKED)
        val target = mutableStateOf<Int?>(25)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple, darkTheme = false) {
                val audio = audioSettingsSection(false, false, false, false, false, {}, false, {}, false, {}, {},
                    gameModeVisible = true, gameModeTargetMs = NativeGameModePolicy.configuredTargetMs(target.value),
                    onGameModeTargetChanged = { target.value = it })
                LazyColumn { audio?.let { styledListSection(it) } }
            }
        }
        compose.onNodeWithText("Receiver target · 25 ms").assertExists()
        compose.onNodeWithContentDescription("Receiver target · 25 ms")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(35f) }
        compose.onNodeWithText("Receiver target · 35 ms").assertExists()
        compose.runOnIdle { assertEquals(35, target.value) }
        compose.runOnIdle { target.value = null }
        compose.onNodeWithText("Receiver target · ${BuildConfig.GAME_RECEIVER_TARGET_MS} ms").assertExists()
        compose.runOnIdle { assertNull(target.value) }
    }

    @Test fun supportedAttemptFailureIsDistinctFromUnavailableAndRestoration() {
        val supported = State(desiredOn = true, available = true)
        for (issue in listOf(Issue.REQUEST_FAILED, Issue.REPORT_UNCONFIRMED, Issue.CLOCK_UNCONFIRMED)) {
            assertEquals(R.string.native_game_mode_start_failed,
                nativeGameModeDescription(supported.copy(issue = issue), true))
            assertEquals(R.string.native_game_mode_start_failed,
                nativeGameModeDescription(supported.copy(available = false, issue = issue), true))
            assertEquals(R.string.native_game_mode_description,
                nativeGameModeDescription(supported.copy(issue = issue), false))
        }
        assertEquals(R.string.native_game_mode_waiting,
            nativeGameModeDescription(supported.copy(issue = Issue.WAITING_FOR_AUDIO), true))
        assertEquals(R.string.native_game_mode_waiting_timing,
            nativeGameModeDescription(supported.copy(issue = Issue.WAITING_FOR_TIMING), true))
        assertEquals(R.string.native_game_mode_unavailable,
            nativeGameModeDescription(supported.copy(issue = Issue.UNSUPPORTED), true))
        val failedRestore = supported.copy(issue = Issue.RESTORE_UNCONFIRMED, remoteRestorePending = true)
        assertEquals(R.string.native_game_mode_restore_failed, nativeGameModeDescription(failedRestore, false))
        assertEquals(R.string.native_game_mode_start_failed,
            nativeGameModeDescription(supported.copy(issue = Issue.CLOCK_UNCONFIRMED, remoteRestorePending = true), true))
        assertEquals(R.string.native_game_mode_stopping,
            nativeGameModeDescription(failedRestore.copy(restoring = true), false))
    }

    @Test fun failedStartCleanupDescribesTheUsersOnChoice() {
        for (issue in listOf(Issue.REQUEST_FAILED, Issue.REPORT_UNCONFIRMED, Issue.CLOCK_UNCONFIRMED,
            Issue.RESTORE_UNCONFIRMED, Issue.OWNER_LOST)) {
            for (restoring in listOf(false, true)) {
                val failed = State(desiredOn = true, available = true, restoring = restoring,
                    remoteRestorePending = true, issue = issue)
                assertEquals(R.string.native_game_mode_start_failed, nativeGameModeDescription(failed, true))
                assertEquals(if (restoring) R.string.native_game_mode_stopping else R.string.native_game_mode_restore_failed,
                    nativeGameModeDescription(failed, false))
            }
        }
    }

    @Test fun normalRestoreObligationIsNotAnErrorDuringStartupOrActivePlayback() {
        val starting = State(desiredOn = true, available = true,
            remoteRestorePending = true, issue = Issue.NONE)
        assertEquals(R.string.native_game_mode_starting, nativeGameModeDescription(starting, true))
        assertEquals(R.string.native_game_mode_description,
            nativeGameModeDescription(starting.copy(active = true), true))
        assertEquals(R.string.native_game_mode_stopping,
            nativeGameModeDescription(starting.copy(restoring = true), false))
        assertEquals(R.string.native_game_mode_starting,
            nativeGameModeDescription(starting.copy(restoring = true), true))
    }
}
