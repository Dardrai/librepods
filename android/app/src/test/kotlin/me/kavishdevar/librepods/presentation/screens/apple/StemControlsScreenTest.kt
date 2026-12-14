/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemCameraAction
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.CallControlAction
import me.kavishdevar.librepods.core.devices.StemGestureControlState
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-w448dp-h998dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class StemControlsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun staleOrIncompleteRequestsNeverStandInForTheCurrentControls() {
        val state = AppleState(controlSession = 4)
        val controls = StemGestureControlState(session = 4, ownerGeneration = state.stemActionGeneration,
            eligible = true, desiredMask = 7, requestedMask = 7, requestedButtonSend = false)
        assertNull(stemActionNotice(state, controls, true))
        assertNull(stemActionNotice(state, controls.copy(requestedButtonSend = null), false))
        for (incomplete in listOf(
            controls.copy(session = 3),
            controls.copy(ownerGeneration = state.stemActionGeneration + 1),
            controls.copy(requestedMask = null),
            controls.copy(requestedMask = 0),
            controls.copy(requestedButtonSend = null),
            controls.copy(desiredMask = 0, requestedMask = 0, desiredButtonSend = true),
        )) assertEquals(R.string.stem_ui_unapplied, stemActionNotice(state, incomplete, true))
        assertEquals(R.string.stem_ui_paused, stemActionNotice(state, controls.copy(eligible = false), true))
        val remote = state.copy(owns = false, liveControlReports = setOf(ControlCommandIdentifier.OWNS_CONNECTION))
        assertEquals(R.string.stem_ui_paused, stemActionNotice(remote, controls, true))
    }

    @Test fun hubKeepsSavedChoicesVisibleUntilTheNewAirPodHasItsOwnRequests() {
        val context = RuntimeEnvironment.getApplication()
        val switching = context.getString(R.string.stem_ui_primary_change)
        val unapplied = context.getString(R.string.stem_ui_unapplied)
        val connect = context.getString(R.string.stem_controls_connect)
        var state by mutableStateOf(AppleState(controlSession = 1))
        var controls by mutableStateOf(StemGestureControlState(session = 1, eligible = true,
            ownerGeneration = state.stemActionGeneration, desiredMask = 7, requestedMask = 7))
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemControlsContent(settings = AppleSettings(leftSinglePressAction = StemAction.NEXT_TRACK),
                    connected = state.controlSession > 0, supportsCallControls = false, endCallSinglePress = null,
                    navigateBack = {}, navigateToPressAction = { _, _ -> }, navigateToLongPress = {},
                    navigateToCameraControl = {}, navigateToCallControl = {}, navigateToGestureSettings = {},
                    actionNotice = stemActionNotice(state, controls, false))
            }
        }
        compose.onNodeWithText(unapplied).assertDoesNotExist()
        compose.runOnIdle { state = state.copy(stemPrimarySwitching = true, stemPrimaryGeneration = 1) }
        compose.onNodeWithText(switching).assertIsDisplayed()
        compose.onAllNodesWithText("Next track").assertCountEquals(3)
        compose.runOnIdle { state = state.copy(stemPrimarySwitching = false) }
        compose.onNodeWithText(switching).assertDoesNotExist()
        compose.onNodeWithText(unapplied).assertIsDisplayed()
        compose.runOnIdle { controls = controls.copy(ownerGeneration = state.stemActionGeneration) }
        compose.onNodeWithText(unapplied).assertDoesNotExist()
        compose.runOnIdle { state = AppleState(controlSession = 0) }
        compose.onNodeWithText(connect).assertIsDisplayed()
        compose.onNodeWithText(switching).assertDoesNotExist()
        compose.onNodeWithText(unapplied).assertDoesNotExist()
        compose.runOnIdle { state = AppleState(controlSession = 2) }
        compose.onNodeWithText(unapplied).assertIsDisplayed()
        compose.runOnIdle { controls = controls.copy(session = 2, ownerGeneration = state.stemActionGeneration) }
        compose.onNodeWithText(unapplied).assertDoesNotExist()
        compose.onAllNodesWithText("Next track").assertCountEquals(3)
    }

    @Test fun hubShowsActualDefaultsAndPreservesSideAndGestureNavigation() {
        val presses = mutableListOf<Pair<String, StemPressType>>()
        val holds = mutableListOf<String>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemControlsContent(
                    settings = AppleSettings(), connected = true, supportsCallControls = false,
                    endCallSinglePress = null, navigateBack = {},
                    navigateToPressAction = { side, type -> presses += side to type },
                    navigateToLongPress = { holds += it }, navigateToCameraControl = {},
                    navigateToCallControl = {}, navigateToGestureSettings = {},
                )
            }
        }
        compose.onAllNodesWithText("Play / pause").assertCountEquals(2)
        compose.onAllNodesWithText("Next track").assertCountEquals(2)
        compose.onAllNodesWithText("Previous track").assertCountEquals(2)
        compose.onNodeWithText("AirPods default").assertDoesNotExist()
        for (side in listOf("left", "right")) {
            for (type in stemClickTypes) {
                compose.onNodeWithTag("stem-$side-${type.name}").performScrollTo().performClick()
            }
            compose.onNodeWithTag("stem-$side-LONG_PRESS").performScrollTo().performClick()
        }
        compose.runOnIdle {
            assertEquals(listOf("left", "right").flatMap { side -> stemClickTypes.map { side to it } }, presses)
            assertEquals(listOf("left", "right"), holds)
        }
    }

    @Test fun hubKeepsCameraCallsAndGestureDetailsReachableWithoutDiagnostics() {
        var cameraClicks = 0
        var gestureClicks = 0
        val calls = mutableListOf<String>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemControlsContent(
                    settings = AppleSettings(cameraAction = StemCameraAction.HOLD), connected = false,
                    supportsCallControls = true, endCallSinglePress = false, navigateBack = {},
                    navigateToPressAction = { _, _ -> }, navigateToLongPress = {},
                    navigateToCameraControl = { cameraClicks++ }, navigateToCallControl = { calls += it },
                    navigateToGestureSettings = { gestureClicks++ },
                )
            }
        }
        compose.onNodeWithText("Connect AirPods to change these controls.").assertIsDisplayed()
        compose.onNodeWithTag("stem-camera-control").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("Hang Up").performScrollTo().performClick()
        compose.onNodeWithTag("stem-gesture-settings").performScrollTo().performClick()
        compose.onNodeWithTag("camera-diagnostics-capture").assertDoesNotExist()
        compose.onNodeWithText("Host control requested").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, cameraClicks)
            assertEquals(1, gestureClicks)
            assertEquals(listOf(CallControlAction.HANG_UP.route), calls)
        }
    }

    @Test fun explicitDefaultHasOneSelectedChoiceAndChangesStorageOnlyAfterTap() {
        val actions = mutableListOf<StemAction>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPressActionContent(
                    settings = AppleSettings(rightDoublePressAction = StemAction.NEXT_TRACK),
                    bud = "right", press = "DOUBLE_PRESS", connected = true, writing = false,
                    error = null, navigateBack = {}, onAction = { actions += it },
                )
            }
        }
        compose.onAllNodesWithText("Next track").assertCountEquals(1)
        compose.onNodeWithTag("stem-action-NEXT_TRACK").assertDoesNotExist()
        compose.onNodeWithTag("stem-action-NATIVE").assertIsSelected()
        compose.onNodeWithText("Default").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<StemAction>(), actions) }
        compose.onNodeWithTag("stem-action-NATIVE").performClick()
        compose.runOnIdle { assertEquals(listOf(StemAction.NATIVE), actions) }
    }

    @Test fun disconnectedAndSavingPickersCannotChangeActions() {
        var connected by mutableStateOf(false)
        var writing by mutableStateOf(false)
        val actions = mutableListOf<StemAction>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPressActionContent(
                    settings = AppleSettings(), bud = "left", press = "SINGLE_PRESS",
                    connected = connected, writing = writing, error = null, navigateBack = {},
                    onAction = { actions += it },
                )
            }
        }
        compose.onNodeWithTag("stem-action-DO_NOTHING").assertIsNotEnabled().performClick()
        compose.runOnIdle { connected = true }
        compose.onNodeWithTag("stem-action-DO_NOTHING").assertIsEnabled()
        compose.runOnIdle { writing = true }
        compose.onNodeWithTag("stem-action-DO_NOTHING").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(emptyList<StemAction>(), actions) }
    }

    @Test fun invalidRouteCannotSelectAnAction() {
        assertNull(resolveStemSide("Left"))
        assertNull(resolveStemSide("both"))
        assertNull(resolveStemPressType("LONG_PRESS"))
        assertNull(resolveStemPressType("SWIPE_UP"))
        assertNull(resolveStemPressType("single_press"))
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPressActionContent(
                    settings = AppleSettings(), bud = "both", press = "SINGLE_PRESS",
                    connected = true, writing = false, error = null, navigateBack = {},
                    onAction = { error("An invalid route cannot write") },
                )
            }
        }
        compose.onNodeWithTag("stem-action-NATIVE").assertDoesNotExist()
        compose.onNodeWithText("This control is unavailable. Go back and choose a stem control.").assertIsDisplayed()
    }

    @Test fun noiseActionExposesModeEditorEvenWhenBothHoldsUseAssistant() {
        var settings by mutableStateOf(AppleSettings(
            leftLongPressAction = StemAction.DIGITAL_ASSISTANT,
            rightLongPressAction = StemAction.DIGITAL_ASSISTANT,
        ))
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPressActionContent(
                    settings = settings, bud = "left", press = "SINGLE_PRESS", connected = true,
                    writing = false, error = null, navigateBack = {},
                    onAction = { settings = settings.copy(leftSinglePressAction = it) },
                    noiseModeCycle = { Text("Listening modes editor") },
                )
            }
        }
        compose.onNodeWithText("Listening modes editor").assertDoesNotExist()
        compose.onNodeWithTag("stem-action-CYCLE_NOISE_CONTROL_MODES").performScrollTo().performClick()
        compose.onNodeWithText("Listening modes editor").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("stem-action-NATIVE").performScrollTo().performClick()
        compose.onNodeWithText("Listening modes editor").assertDoesNotExist()
    }

    @Test fun rightTriplePressCanBeAssignedConversationAwareness() {
        var route by mutableStateOf<Pair<String, StemPressType>?>(null)
        val assignments = mutableListOf<Triple<String, StemPressType, StemAction>>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                val target = route
                if (target == null) {
                    StemControlsContent(
                        settings = AppleSettings(), connected = true, supportsCallControls = false,
                        endCallSinglePress = null, navigateBack = {},
                        navigateToPressAction = { side, type -> route = side to type },
                        navigateToLongPress = {}, navigateToCameraControl = {},
                        navigateToCallControl = {}, navigateToGestureSettings = {},
                        supportsConversationAwareness = true,
                    )
                } else {
                    StemPressActionContent(
                        settings = AppleSettings(), bud = target.first, press = target.second.name,
                        connected = true, writing = false, error = null, navigateBack = {},
                        onAction = { assignments += Triple(target.first, target.second, it) },
                        supportsConversationAwareness = true,
                    )
                }
            }
        }
        compose.onNodeWithTag("stem-right-TRIPLE_PRESS").performScrollTo().performClick()
        compose.onNodeWithTag("stem-action-TOGGLE_CONVERSATION_AWARENESS").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(Triple("right", StemPressType.TRIPLE_PRESS, StemAction.TOGGLE_CONVERSATION_AWARENESS)), assignments)
        }
    }

    @Test fun unsupportedConversationAwarenessIsHiddenUnlessAlreadySavedAndNeverRewritten() {
        var settings by mutableStateOf(AppleSettings())
        val actions = mutableListOf<StemAction>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPressActionContent(
                    settings = settings, bud = "right", press = "TRIPLE_PRESS", connected = true,
                    writing = false, error = null, navigateBack = {}, onAction = { actions += it },
                    supportsConversationAwareness = false,
                )
            }
        }
        compose.onNodeWithTag("stem-action-TOGGLE_CONVERSATION_AWARENESS").assertDoesNotExist()
        compose.runOnIdle { settings = settings.copy(rightTriplePressAction = StemAction.TOGGLE_CONVERSATION_AWARENESS) }
        compose.onNodeWithTag("stem-action-TOGGLE_CONVERSATION_AWARENESS")
            .performScrollTo().assertIsSelected().assertIsNotEnabled().performClick()
        compose.onNodeWithText("Unavailable on these AirPods").assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<StemAction>(), actions) }
    }
}
