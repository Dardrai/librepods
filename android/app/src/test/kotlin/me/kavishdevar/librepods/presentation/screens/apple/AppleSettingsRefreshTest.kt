package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.database.app.AppStateEntity
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
// Keep Espresso's input bridge and Compose density on the same supported API 33 runtime.
@Config(sdk = [33], application = Application::class, qualifiers = "w448dp-h998dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppleSettingsRefreshTest {
    @get:Rule val compose = createComposeRule()

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun directStemDevicesOfferOneMenuInsteadOfSeparateHoldAndCallSections() {
        val navigation = mutableListOf<String>()
        var writes = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                SettingsScreen(navigateToStemControls = { navigation += "stem" },
                    navigateToLeftLongPress = { navigation += "left" },
                    navigateToCallControl = { navigation += it }, setBoolean = { _, _ -> writes++ })
            }
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("stem-controls-entry"))
        compose.onAllNodesWithText(text(R.string.stem_controls_title)).assertCountEquals(1)
        compose.onNodeWithText(text(R.string.press_and_hold_airpods)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.call_controls)).assertDoesNotExist()
        compose.runOnIdle { assertTrue(navigation.isEmpty()); assertEquals(0, writes) }
        compose.onNodeWithTag("stem-controls-entry").assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("stem"), navigation); assertEquals(0, writes) }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun donglesNonStemModelsAndMissingRoutesKeepTheirExistingControlsReachable() {
        data class DeviceCase(val model: AirPodsModel, val dongle: Boolean, val hasStemRoute: Boolean)
        val cases = listOf(DeviceCase(AirPodsModel.AIRPODS_PRO_3, true, true),
            DeviceCase(AirPodsModel.AIRPODS_MAX_USBC, false, true),
            DeviceCase(AirPodsModel.AIRPODS_PRO_3, false, false))
        val current = mutableStateOf(cases.first())
        val navigation = mutableListOf<String>()
        compose.setContent {
            val device = current.value
            key(device) {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    SettingsScreen(model = device.model, dongle = device.dongle,
                        navigateToStemControls = if (device.hasStemRoute) ({ navigation += "stem" }) else null,
                        navigateToLeftLongPress = { navigation += "left" },
                        navigateToCallControl = { navigation += it })
                }
            }
        }
        for (device in cases) {
            compose.runOnIdle { current.value = device; navigation.clear() }
            if (device.model == AirPodsModel.AIRPODS_PRO_3) {
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text(R.string.press_and_hold_airpods)))
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text(R.string.left)))
                compose.onNodeWithText(text(R.string.left)).assertIsDisplayed().performTouchInput { click() }
            }
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text(R.string.hang_up)))
            compose.onNodeWithTag("stem-controls-entry").assertDoesNotExist()
            compose.onNodeWithText(text(R.string.hang_up)).assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
            compose.runOnIdle {
                assertEquals(if (device.model == AirPodsModel.AIRPODS_PRO_3) listOf("left", "hang_up") else listOf("hang_up"), navigation)
            }
        }
    }

    @Test fun batteryHeaderDoesNotReserveAnEmptyReadout() {
        val state = mutableStateOf(AppleState())
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Material) { SettingsScreen(state = state.value) }
        }
        val batteryHealth = compose.onNodeWithText(text(R.string.battery_health_title))
        val withoutBattery = batteryHealth.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle {
            state.value = AppleState(battery = setOf(Battery(BatteryComponent.CASE, 80, BatteryStatus.CHARGING)))
        }
        compose.onNodeWithText("80%", substring = true).assertIsDisplayed()
        assertTrue(batteryHealth.fetchSemanticsNode().boundsInRoot.top > withoutBattery)
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun aboutOffersOneFirmwareUpdateEntryBeforeTheVersionIsRead() {
        var opened = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                SettingsScreen(firmware = "", navigateToVersion = { opened++ })
            }
        }
        val firmware = text(R.string.firmware_update_status)
        compose.onNodeWithText(firmware).assertDoesNotExist()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(firmware))
        compose.onAllNodesWithText(firmware).assertCountEquals(1)
        compose.onNodeWithText(text(R.string.about)).assertIsDisplayed()
        compose.onNodeWithText(firmware)
            .assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun connectionOffersTheDevicePopupPreferenceWithoutAPcLink() {
        var newSettings: AppleSettings? = null
        val settings = AppleSettings(showIslandPopup = false)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                SettingsScreen(settings = settings, updateSettings = { newSettings = it(settings) })
            }
        }
        val popup = text(R.string.show_island_popup)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(popup))
        compose.onNodeWithText(popup).assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertEquals(settings.copy(showIslandPopup = true), newSettings) }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun chargingStaysReachableWithoutBatteryHealthOnOlderModelsAndDongles() {
        val chargeLimit = ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE
        val dongle = mutableStateOf(false)
        val writes = mutableListOf<Pair<ControlCommandIdentifier, Boolean>>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                SettingsScreen(
                    model = AirPodsModel.AIRPODS_PRO_2_USBC,
                    dongle = dongle.value,
                    state = AppleState(controlStates = mapOf(chargeLimit to byteArrayOf(0))),
                    setBoolean = { id, enabled -> writes += id to enabled },
                )
            }
        }
        val label = text(R.string.optimized_charging)
        for (isDongle in listOf(false, true)) {
            compose.runOnIdle { dongle.value = isDongle }
            compose.onNodeWithText(text(R.string.battery_health_title)).assertDoesNotExist()
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
            compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        }
        compose.runOnIdle { assertEquals(listOf(chargeLimit to true, chargeLimit to true), writes) }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun recorderRemainsReachableWhenTheFirmwareBuildCannotBeRead() {
        var opened = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                SettingsScreen(firmware = "", navigateToRecording = { opened++ })
            }
        }
        val label = text(R.string.recorder)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun liveOffAndEqualizerReportsKeepControlsVisibleWhenFirmwareCannotBeRead() {
        val allowOff = ControlCommandIdentifier.ALLOW_OFF_OPTION
        val state = AppleState(controlStates = mapOf(allowOff to byteArrayOf(1)), liveControlReports = setOf(allowOff),
            customEqReported = true)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) { SettingsScreen(state = state, firmware = "") }
        }
        for (resource in listOf(R.string.equalizer, R.string.off_listening_mode)) {
            val label = text(resource)
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
            compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled()
        }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun hearingAidRemainsReachableWithoutAnAvailableSettingsTransport() {
        var opened = 0
        var writes = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                SettingsScreen(navigateToHearingAid = { opened++ }, setBoolean = { _, _ -> writes++ })
            }
        }
        val label = text(R.string.hearing_aid)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, opened); assertEquals(0, writes) }
    }

    // Apple backdrop AGSL is incomplete in Robolectric; test its actual input and semantics separately.
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun settingsHaveNoManualRefreshAndOpeningDoesNotDisconnectOrWrite() {
        var actions = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                SettingsScreen(disconnect = { actions++ }, setBoolean = { _, _ -> actions++ })
            }
        }
        scrollToBottom()
        compose.onNodeWithText(text(R.string.refresh_device_settings)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.refresh_device_settings_busy)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.refresh_device_settings_description)).assertDoesNotExist()
        compose.runOnIdle { assertEquals("Opening settings must not change the connection or device settings", 0, actions) }
        compose.onNodeWithText(text(R.string.disconnect)).assertIsDisplayed().assertIsEnabled()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals("Disconnect remains an explicit user action", 1, actions) }
    }

    @Config(qualifiers = "w320dp-h900dp-mdpi")
    @Test fun materialSettingsFitNarrowLightScreenAtLargeText() {
        renderMaterial(dark = false, fontScale = 1.3f, name = "light-narrow-large")
    }

    @Test fun materialSettingsRemainReadableInDarkAppearance() {
        renderMaterial(dark = true, fontScale = 1f, name = "dark-material")
    }

    @Test fun legacyUnpaidStateCannotDisableSupportedAudioControls() {
        var requested: ControlCommandIdentifier? = null
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Material) {
                SettingsScreen(
                    setBoolean = { id, _ -> requested = id })
            }
        }
        val label = text(R.string.conversation_awareness)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG, requested) }
    }

    @Config(qualifiers = "w320dp-h900dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun savedChoicesDoNotAddABannerOnNarrowAppleScreen() = savedChoicesWithoutBanner(DesignSystem.Apple, "narrow")

    @Config(qualifiers = "w320dp-h900dp-mdpi")
    @Test fun savedChoicesDoNotAddABannerOnNarrowMaterialScreen() = savedChoicesWithoutBanner(DesignSystem.Material, "narrow")

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun savedChoicesDoNotAddABannerOnWideAppleScreen() = savedChoicesWithoutBanner(DesignSystem.Apple, "wide")

    @Test fun savedChoicesDoNotAddABannerOnWideMaterialScreen() = savedChoicesWithoutBanner(DesignSystem.Material, "wide")

    private fun savedChoicesWithoutBanner(theme: DesignSystem, width: String) {
        val writes = mutableListOf<Pair<ControlCommandIdentifier, Boolean>>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.3f)) {
                LibrePodsTheme(designSystem = theme) {
                    SettingsScreen(
                        setBoolean = { id, value -> writes += id to value },
                        settings = AppleSettings(savedUnconfirmedChoices = mapOf("desired_noise_modes_cycle" to "0b")))
                }
            }
        }
        compose.onNodeWithText("Saved choices").assertDoesNotExist()
        compose.onAllNodesWithText("not confirmed", substring = true).assertCountEquals(0)
        val name = text(R.string.name)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(name))
        compose.onNodeWithText(name).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Saved choices").assertDoesNotExist()
        assertTrue("Displaying saved state must not issue an accessory command", writes.isEmpty())
        if (theme == DesignSystem.Apple) return // Robolectric legacy rendering cannot capture the Apple RuntimeShader.
        val output = File("build/overlay-previews/device-settings-${theme.name.lowercase()}-$width-clean.png")
        output.parentFile.mkdirs()
        output.outputStream().use { assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun earDetectionSwitchUsesSavedReportAndPendingChoicesInTheSameOrderAsAutomation() {
        val id = ControlCommandIdentifier.EAR_DETECTION_CONFIG
        val disabled = AppleSettings(earDetectionEnabled = false)
        val enabled = AppleSettings(earDetectionEnabled = true)
        val cases = listOf(
            Triple(AppleState(), disabled, true),
            Triple(AppleState(controlStates = mapOf(id to byteArrayOf(1))), enabled, true),
            Triple(AppleState(controlStates = mapOf(id to byteArrayOf(2)),
                requestedControls = mapOf(id to byteArrayOf(1))), enabled, true),
            Triple(AppleState(controlStates = mapOf(id to byteArrayOf(1)),
                requestedControls = mapOf(id to byteArrayOf(2))), disabled, false),
            Triple(AppleState(controlStates = mapOf(id to byteArrayOf(1)),
                requestedControls = mapOf(id to byteArrayOf(0))), enabled, true),
        )
        val choice = mutableStateOf(cases.first())
        val writes = mutableListOf<Pair<ControlCommandIdentifier, Boolean>>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Material) {
                SettingsScreen(
                    setBoolean = { control, value -> writes += control to value },
                    state = choice.value.first, settings = choice.value.second)
            }
        }
        val label = text(R.string.ear_detection)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        assertTrue("Displaying a choice must not send it", writes.isEmpty())
        for ((index, case) in cases.withIndex()) {
            compose.runOnIdle { choice.value = case }
            compose.waitForIdle()
            compose.onNodeWithText(label).assertIsDisplayed().performTouchInput { click() }
            compose.runOnIdle { assertEquals(id to case.third, writes[index]) }
        }
        assertEquals(cases.size, writes.size)
    }

    private fun renderMaterial(dark: Boolean, fontScale: Float, name: String) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                LibrePodsTheme(darkTheme = dark, designSystem = DesignSystem.Material) {
                    SettingsScreen()
                }
            }
        }
        scrollToBottom()
        compose.onNodeWithText(text(R.string.refresh_device_settings)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.refresh_device_settings_description)).assertDoesNotExist()
        val disconnect = compose.onNodeWithText(text(R.string.disconnect))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Disconnect must retain a full touch target", disconnect.height >= 48f)
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val output = File("build/overlay-previews/automatic-settings-$name.png")
        output.parentFile.mkdirs()
        output.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun scrollToBottom() {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text(R.string.disconnect)))
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)

    @Composable
    private fun SettingsScreen(
        disconnect: () -> Unit = {},
        setBoolean: (ControlCommandIdentifier, Boolean) -> Unit = { _, _ -> },
        state: AppleState = AppleState(),
        settings: AppleSettings = AppleSettings(),
        navigateToHearingAid: () -> Unit = {},
        firmware: String = "9A348",
        navigateToRecording: () -> Unit = {},
        navigateToVersion: () -> Unit = {},
        updateSettings: ((AppleSettings) -> AppleSettings) -> Unit = {},
        model: AirPodsModel = AirPodsModel.AIRPODS_PRO_3,
        dongle: Boolean = false,
        navigateToStemControls: (() -> Unit)? = null,
        navigateToLeftLongPress: () -> Unit = {},
        navigateToCallControl: (String) -> Unit = {},
    ) {
        AppleSettingsScreen(
            uiState = AppleUiState(state = state, settings = settings, metadata = AppleMetadata(name = "AirPods Pro 3",
                model = model, modelName = "AirPods Pro 3", modelNumber = "A3063",
                version1 = firmware),
                appState = AppStateEntity(isPremium = false, timeUntilFOSSPremiumExpiry = 1)),
            setControlCommandInt = { _, _ -> },
            setControlCommandBoolean = setBoolean,
            writeATTCharacteristic = { _, _ -> },
            updateSettings = updateSettings,
            disconnect = disconnect,
            navigateBack = null,
            navigateToRename = {},
            navigateToHearingProtection = {},
            navigateToHearingAid = navigateToHearingAid,
            navigateToLeftLongPress = navigateToLeftLongPress,
            navigateToRightLongPress = {},
            navigateToEqualizer = {},
            navigateToHeadTracking = {},
            navigateToAccessibility = {},
            navigateToVersion = navigateToVersion,
            navigateToBatteryHealth = {},
            navigateToStemControls = navigateToStemControls,
            navigateToCallControlScreen = navigateToCallControl,
            navigateToMicrophoneSettings = {},
            navigateToRecordingScreen = navigateToRecording,
            navigateToHeartRateScreen = {},
            navigateToDebugScreen = {},
            dongle = dongle,
        )
    }
}
