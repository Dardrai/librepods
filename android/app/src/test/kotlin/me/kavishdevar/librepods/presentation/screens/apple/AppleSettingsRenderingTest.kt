/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.io.File
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import me.kavishdevar.librepods.utils.NativeGameModeController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w448dp-h998dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppleSettingsRenderingTest {
    @get:Rule val compose = createComposeRule()

    @Test fun overviewKeepsLiveSwitchesAndScrollPositionInBothAppleThemes() {
        val dark = mutableStateOf(false)
        val initial = sampleState()
        val current = mutableStateOf(initial)
        var writes = 0
        compose.setContent {
            LibrePodsTheme(darkTheme = dark.value, designSystem = DesignSystem.Apple) {
                Box(Modifier.requiredSize(448.dp, 998.dp).testTag("airpods-settings-preview")) {
                    SettingsPreview(current.value, onWrite = { writes++ })
                }
            }
        }

        for (isDark in listOf(false, true)) {
            val theme = if (isDark) "dark" else "light"
            compose.runOnIdle { dark.value = isDark; current.value = initial }
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToIndex(0)
            settle()
            compose.onNodeWithText(text(R.string.battery_health_title)).assertIsDisplayed()
            capture("$theme-top")

            // Exercise the real keyed lazy list and its lower group of five Apple switches.
            list.performScrollToNode(hasText(text(R.string.ear_detection)))
            list.performScrollToNode(hasText(text(R.string.sleep_detection)))
            settle()
            for (id in listOf(R.string.ear_detection, R.string.pause_when_removed,
                R.string.automatically_connect, R.string.show_island_popup, R.string.sleep_detection)) {
                compose.onNodeWithText(text(id)).assertIsDisplayed()
            }
            val automatic = compose.onNode(isToggleable() and
                hasAnyAncestor(hasText(text(R.string.automatically_connect))))
            automatic.assertIsOn()
            val ear = compose.onNodeWithText(text(R.string.ear_detection))
            val before = ear.fetchSemanticsNode().boundsInRoot
            compose.runOnIdle {
                val old = current.value
                current.value = old.copy(state = old.state.copy(controlStates = old.state.controlStates +
                    (ControlCommandIdentifier.SMART_ROUTING_MODE to byteArrayOf(2))))
            }
            settle()
            automatic.assertIsDisplayed().assertIsOff()
            val after = ear.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("A live control report must preserve the scrolled section", before.top, after.top, 1f)
            capture("$theme-connection")
        }
        assertEquals("Scrolling, theme changes and reports must not send accessory commands", 0, writes)
    }

    @Test fun lazySectionsStayReachableAtLargeFontInBothDesigns() {
        val design = mutableStateOf(DesignSystem.Apple)
        var writes = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
                LibrePodsTheme(darkTheme = true, designSystem = design.value) {
                    Box(Modifier.requiredSize(320.dp, 640.dp).testTag("airpods-settings-preview")) {
                        SettingsPreview(sampleState(), onWrite = { writes++ })
                    }
                }
            }
        }
        for (currentDesign in listOf(DesignSystem.Apple, DesignSystem.Material)) {
            compose.runOnIdle { design.value = currentDesign }
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToIndex(0)
            list.performScrollToNode(hasText(text(R.string.native_game_mode)))
            settle()
            compose.onNodeWithText(text(R.string.native_game_mode)).assertIsDisplayed()
            // Playback is several screens farther down. The old one-item AudioSettings composed it
            // as soon as Game Mode appeared, even though no playback control could be seen.
            compose.onNodeWithText(text(R.string.conversation_awareness_pause_music)).assertDoesNotExist()
            capture("${currentDesign}-large-audio")

            for (id in listOf(R.string.native_game_mode_adaptive_buffer, R.string.personalized_volume,
                R.string.loud_sound_reduction, R.string.equalizer, R.string.conversation_awareness,
                R.string.conversation_awareness_pause_music, R.string.relative_conversation_awareness_volume,
                R.string.stem_controls_title, R.string.ear_detection, R.string.pause_when_removed,
                R.string.automatically_connect, R.string.show_island_popup, R.string.sleep_detection,
                R.string.accessibility, R.string.disconnect)) {
                list.performScrollToNode(hasText(text(id)))
                compose.onNodeWithText(text(id)).assertIsDisplayed()
            }
            for (prefix in listOf("Receiver target", text(R.string.conversation_volume_first), text(R.string.conversation_volume_second))) {
                list.performScrollToNode(hasText(prefix, substring = true))
                compose.onNodeWithText(prefix, substring = true).assertIsDisplayed()
            }
            list.performScrollToNode(hasText(text(R.string.ear_detection)))
            settle()
            capture("${currentDesign}-large-connection")
        }
        assertEquals("Rendering and scrolling must not send commands", 0, writes)
    }

    @Composable
    private fun SettingsPreview(current: AppleUiState, onWrite: () -> Unit) {
        AppleSettingsScreen(
            uiState = current,
            setControlCommandInt = { _, _ -> onWrite() },
            setControlCommandBoolean = { _, _ -> onWrite() },
            writeATTCharacteristic = { _, _ -> onWrite() },
            updateSettings = { onWrite() },
            disconnect = {},
            navigateBack = {},
            navigateToRename = {},
            navigateToHearingProtection = {},
            navigateToHearingAid = {},
            navigateToLeftLongPress = {},
            navigateToRightLongPress = {},
            navigateToEqualizer = {},
            navigateToHeadTracking = {},
            navigateToAccessibility = {},
            navigateToVersion = {},
            navigateToCallControlScreen = {},
            navigateToMicrophoneSettings = {},
            navigateToRecordingScreen = {},
            navigateToHeartRateScreen = {},
            navigateToDebugScreen = {},
            navigateToBatteryHealth = {},
            navigateToStemControls = {},
            gameMode = NativeGameModeController.State(available = true, hostSupported = true, adaptiveBufferAvailable = true),
        )
    }

    private fun sampleState(): AppleUiState {
        val controls = mapOf(
            ControlCommandIdentifier.LISTENING_MODE to byteArrayOf(4),
            ControlCommandIdentifier.AUTO_ANC_STRENGTH to byteArrayOf(50),
            ControlCommandIdentifier.ALLOW_OFF_OPTION to byteArrayOf(1),
            ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG to byteArrayOf(1),
            ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG to byteArrayOf(1),
            ControlCommandIdentifier.EAR_DETECTION_CONFIG to byteArrayOf(2),
            ControlCommandIdentifier.SMART_ROUTING_MODE to byteArrayOf(1),
            ControlCommandIdentifier.SLEEP_DETECTION_CONFIG to byteArrayOf(1),
            ControlCommandIdentifier.MIC_MODE to byteArrayOf(0),
        )
        return AppleUiState(
            state = AppleState(
                battery = setOf(
                    Battery(BatteryComponent.LEFT, 91, BatteryStatus.NOT_CHARGING),
                    Battery(BatteryComponent.RIGHT, 93, BatteryStatus.NOT_CHARGING),
                    Battery(BatteryComponent.CASE, 76, BatteryStatus.CHARGING),
                ),
                controlStates = controls,
                liveControlReports = controls.keys,
                loudSoundReductionEnabled = true,
            ),
            settings = AppleSettings(),
            metadata = AppleMetadata(name = "AirPods Pro 3", model = AirPodsModel.AIRPODS_PRO_3,
                modelName = "AirPods Pro 3", modelNumber = "A3063", version1 = "9B47"),
            loudSoundReductionWritable = true,
        )
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(1_500)
        compose.waitForIdle()
    }

    private fun capture(name: String) {
        val image = compose.onNodeWithTag("airpods-settings-preview").captureToImage().asAndroidBitmap()
        val output = File("build/overlay-previews/airpods-settings-$name.png")
        output.parentFile.mkdirs()
        output.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)
}
