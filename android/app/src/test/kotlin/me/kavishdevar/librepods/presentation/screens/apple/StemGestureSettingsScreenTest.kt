package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-w448dp-h998dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class StemGestureSettingsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private val ui = AppleUiState(metadata = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3),
        state = AppleState(controlSession = 1))

    @Test fun nativeControlsKeepPendingAndSavedValuesAndTheirWireChoices() {
        val press = ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL
        val hold = ControlCommandIdentifier.CLICK_HOLD_INTERVAL
        val swipe = ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL
        val volume = ControlCommandIdentifier.VOLUME_SWIPE_MODE
        val shown = ui.copy(state = ui.state.copy(
            controlStates = mapOf(press to byteArrayOf(0), hold to byteArrayOf(1),
                swipe to byteArrayOf(0), volume to byteArrayOf(1)),
            liveControlReports = setOf(press, hold, volume),
            requestedControls = mapOf(press to byteArrayOf(2))),
            settings = AppleSettings(savedUnconfirmedChoices = mapOf("desired_swipe_duration" to "2")))
        val writes = mutableListOf<Pair<ControlCommandIdentifier, Int>>()
        val toggles = mutableListOf<Pair<ControlCommandIdentifier, Boolean>>()
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            StemGestureSettingsContent(shown, true, null,
                { id, value -> writes += id to value }, { id, value -> toggles += id to value })
        } }
        compose.onNodeWithTag("stem-timing-DOUBLE_CLICK_INTERVAL-2").assertIsSelected()
        compose.onNodeWithTag("stem-timing-CLICK_HOLD_INTERVAL-1").assertIsSelected()
        compose.onNodeWithTag("stem-swipe-interval-2").performScrollTo().assertIsSelected()
        assertTrue(writes.isEmpty())
        assertTrue(toggles.isEmpty())
        compose.onNodeWithTag("stem-timing-DOUBLE_CLICK_INTERVAL-0").performScrollTo().performClick()
        compose.onNodeWithTag("stem-timing-CLICK_HOLD_INTERVAL-2").performScrollTo().performClick()
        compose.onNodeWithTag("stem-swipe-interval-1").performScrollTo().performClick()
        compose.onNode(hasText(context.getString(R.string.volume_control)) and hasClickAction())
            .performScrollTo().performClick()
        assertEquals(listOf(press to 0, hold to 2, swipe to 1), writes)
        assertEquals(listOf(volume to false), toggles)
    }

    @Test fun disconnectionDisablesPressAndSwipeControls() {
        val connected = mutableStateOf(true)
        val writes = mutableListOf<ControlCommandIdentifier>()
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            StemGestureSettingsContent(ui, connected.value, null,
                { id, _ -> writes += id }, { id, _ -> writes += id })
        } }
        compose.onNodeWithTag("stem-timing-DOUBLE_CLICK_INTERVAL-1").assertIsEnabled()
        compose.onNodeWithTag("stem-timing-CLICK_HOLD_INTERVAL-1").assertIsEnabled()
        compose.runOnIdle { connected.value = false }
        compose.onNodeWithTag("stem-timing-CLICK_HOLD_INTERVAL-1").assertIsNotEnabled()
        compose.onNodeWithTag("stem-timing-DOUBLE_CLICK_INTERVAL-1").assertIsNotEnabled()
        compose.onNodeWithTag("stem-swipe-interval-1").performScrollTo().assertIsNotEnabled()
        compose.onNode(hasText(context.getString(R.string.volume_control)) and hasClickAction())
            .performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.stem_controls_connect)).assertExists()
        assertTrue(writes.isEmpty())
    }

    @Test fun volumeSwipeControlsRequireTheDeviceCapability() {
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            StemGestureSettingsContent(ui.copy(metadata = AppleMetadata(model = AirPodsModel.AIRPODS_4_ANC)),
                true, null, { _, _ -> }, { _, _ -> })
        } }
        compose.onNodeWithTag("stem-timing-DOUBLE_CLICK_INTERVAL-0").assertIsEnabled()
        compose.onNodeWithText(context.getString(R.string.volume_control)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.volume_swipe_speed)).assertDoesNotExist()
    }

    @Test fun accessibilityShortcutReplacesOnlyTheMovedControls() {
        var navigations = 0
        val writes = mutableListOf<ControlCommandIdentifier>()
        val shown = ui.copy(state = ui.state.copy(
            controlStates = mapOf(ControlCommandIdentifier.IN_CASE_TONE_CONFIG to byteArrayOf(1))))
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            AccessibilitySettingsContent(shown, null, {}, { id, _ -> writes += id }, { id, _ -> writes += id },
                navigateToStemGestureSettings = { navigations++ })
        } }
        compose.onNodeWithText(context.getString(R.string.stem_press_swipe_settings)).performClick()
        assertEquals(1, navigations)
        compose.onNodeWithTag("stem-timing-DOUBLE_CLICK_INTERVAL-0").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.volume_control)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.noise_cancellation_single_airpod)).assertExists()
        compose.onNodeWithText(context.getString(R.string.headphone_accommodations)).assertExists()
        compose.onNodeWithText(context.getString(R.string.tone_volume)).assertExists()
        compose.onNodeWithText(context.getString(R.string.charging_case_sounds)).assertExists()
        assertTrue(writes.isEmpty())
    }

    @Test fun chargingCaseSoundsAppearWhenKnownAndUseTheAirPodsControl() {
        val sounds = ControlCommandIdentifier.IN_CASE_TONE_CONFIG
        val shown = mutableStateOf(ui)
        val writes = mutableListOf<Pair<ControlCommandIdentifier, Boolean>>()
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            AccessibilitySettingsContent(shown.value, null, {}, { _, _ -> error("Unexpected integer write") },
                { id, enabled -> writes += id to enabled }, navigateToStemGestureSettings = {})
        } }
        val label = context.getString(R.string.charging_case_sounds)
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.runOnIdle {
            shown.value = ui.copy(state = ui.state.copy(controlStates = mapOf(sounds to byteArrayOf(1)),
                liveControlReports = setOf(sounds)))
        }
        compose.onNode(hasText(label) and hasClickAction()).performScrollTo().performClick()
        assertEquals(listOf(sounds to false), writes)
    }

    @Test fun accessibilityKeepsLegacyTimingForModelsWithoutStemConfiguration() {
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            AccessibilitySettingsContent(ui.copy(metadata = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_1)),
                null, {}, { _, _ -> }, { _, _ -> }, navigateToStemGestureSettings = {})
        } }
        compose.onNodeWithText(context.getString(R.string.stem_press_swipe_settings)).assertDoesNotExist()
        compose.onNodeWithTag("stem-timing-DOUBLE_CLICK_INTERVAL-0").assertIsEnabled()
        compose.onNodeWithTag("stem-timing-CLICK_HOLD_INTERVAL-0").assertIsEnabled()
    }
}
