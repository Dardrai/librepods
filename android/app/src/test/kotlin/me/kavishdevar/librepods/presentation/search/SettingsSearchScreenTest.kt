/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.search

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.io.File
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.navigation.Screen
import me.kavishdevar.librepods.presentation.screens.apple.AppleSettingsScreen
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
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-w448dp-h998dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsSearchScreenTest {
    @get:Rule val compose = createComposeRule()
    private val address = MacAddress("02:00:00:00:00:01")
    private val main = Screen.AppleScreen(address)

    private val controls = mapOf(
        ControlCommandIdentifier.LISTENING_MODE to byteArrayOf(2),
        ControlCommandIdentifier.ALLOW_OFF_OPTION to byteArrayOf(1),
        ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG to byteArrayOf(1),
    )
    private val state = AppleUiState(
        state = AppleState(controlStates = controls, liveControlReports = controls.keys, loudSoundReductionEnabled = true),
        metadata = AppleMetadata(name = "AirPods Pro 3", model = AirPodsModel.AIRPODS_PRO_3,
            modelName = "AirPods Pro 3", modelNumber = "A3063", version1 = "9B47"),
        loudSoundReductionWritable = true,
    )
    private val entries = deviceSearchEntries(SettingsSearchDevice(address, state.metadata, state.state, gameMode = true))

    @Test fun typingFindsASettingAndChoosingItReturnsIt() {
        for (design in listOf(DesignSystem.Apple, DesignSystem.Material)) search(design)
    }

    private var design by mutableStateOf<DesignSystem?>(null)
    private val chosen = mutableListOf<Screen>()

    private fun search(current: DesignSystem) {
        if (design == null) compose.setContent {
            design?.let {
                key(it) {
                    LibrePodsTheme(designSystem = it) {
                        Box(Modifier.requiredSize(448.dp, 998.dp).testTag("preview")) {
                            SettingsSearchContent(entries + appSearchEntries(appleIdentity = false), {}) { result ->
                                chosen += result.entry.destination
                            }
                        }
                    }
                }
            }
        }
        compose.runOnIdle { design = current; chosen.clear() }
        compose.onNodeWithText(text(R.string.settings_search_hint)).assertIsDisplayed()
        compose.onNodeWithTag("settings-search").performTextInput("volume")
        compose.waitForIdle()
        capture("settings-search-$current")
        compose.onNodeWithTag("settings-search").performTextInput("zzz")
        compose.onNodeWithText(text(R.string.settings_search_no_results)).assertIsDisplayed()
        compose.onNodeWithTag("settings-search").performTextReplacement("ear detection")
        compose.onNodeWithTag("settings-search-result-0").performClick()
        compose.runOnIdle { assertEquals(listOf<Screen>(main), chosen) }
    }

    /** Every entry that promises a row on the main page must have one there, with this very label. */
    @Test fun theMainPageScrollsToEachOfItsSettings() {
        var target by mutableStateOf<SettingsSearchTarget?>(null)
        var writes = 0
        compose.setContent {
            CompositionLocalProvider(LocalSettingsSearchTarget provides target) {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    Box(Modifier.requiredSize(448.dp, 998.dp).testTag("preview")) { MainPage { writes++ } }
                }
            }
        }
        val rows = entries.filter { it.marksRow && it.destination == main }
        assertTrue(rows.size > 10)
        for (row in rows) {
            val next = SettingsSearchTarget(main, text(row.title))
            compose.runOnIdle { target = next }
            compose.mainClock.advanceTimeBy(700)
            compose.waitForIdle()
            assertTrue("No row for ${next.label}", next.reached)
            compose.onAllNodesWithText(next.label, substring = true).onFirst().assertIsDisplayed()
        }
        val ear = SettingsSearchTarget(main, text(R.string.ear_detection))
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { target = ear }
        compose.mainClock.advanceTimeBy(1_000)
        capture("settings-search-marked-row")
        compose.mainClock.autoAdvance = true
        assertEquals("Searching must not change a setting", 0, writes)
    }

    @Composable
    private fun MainPage(onWrite: () -> Unit) = AppleSettingsScreen(
        uiState = state,
        setControlCommandInt = { _, _ -> onWrite() }, setControlCommandBoolean = { _, _ -> onWrite() },
        writeATTCharacteristic = { _, _ -> onWrite() }, updateSettings = { onWrite() },
        disconnect = {}, navigateBack = {}, navigateToRename = {}, navigateToHearingProtection = {},
        navigateToHearingAid = {}, navigateToLeftLongPress = {}, navigateToRightLongPress = {},
        navigateToEqualizer = {}, navigateToHeadTracking = {}, navigateToAccessibility = {},
        navigateToVersion = {}, navigateToCallControlScreen = {}, navigateToMicrophoneSettings = {},
        navigateToRecordingScreen = {}, navigateToHeartRateScreen = {}, navigateToDebugScreen = {},
        navigateToBatteryHealth = {}, navigateToStemControls = {}, navigateToSearch = {},
        gameMode = NativeGameModeController.State(available = true, hostSupported = true, adaptiveBufferAvailable = true),
    )

    private fun capture(name: String) {
        val image = compose.onNodeWithTag("preview").captureToImage().asAndroidBitmap()
        val output = File("build/overlay-previews/$name.png")
        output.parentFile.mkdirs()
        output.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)
}
