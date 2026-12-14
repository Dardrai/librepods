package me.kavishdevar.librepods.presentation.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
import me.kavishdevar.librepods.core.bluetooth.MacAddress

@Serializable
sealed interface Screen: NavKey {
    val showTopBar: Boolean
        get() = true

    @Serializable
    data object Onboarding: Screen {
        override val showTopBar: Boolean = false
    }

    @Serializable
    data object DeviceList: Screen

    @Serializable
    data class AppleScreen(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class Rename(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data object AppSettings: Screen

    @Serializable
    // Retained only to restore navigation saved before the experiment was removed.
    data object CaseSound: Screen

    @Serializable
    data object DongleSettings: Screen

    @Serializable
    data class DongleAirPods(val page: String = "main", val argument: String = ""): Screen

    @Serializable
    data object DongleAccommodations: Screen

    @Serializable
    data object DongleTransparency: Screen

    @Serializable
    data class HeadTracking(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class SpatialCalibration(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class Accessibility(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class HeadphoneAccommodations(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class TransparencyCustomization(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class HearingAid(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class AcousticSeal(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class HearingAidAdjustments(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class StemControls(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class StemPressAction(override val macAddress: MacAddress, val bud: String, val press: String,
        val packageName: String? = null): DeviceScreen

    @Serializable
    data class StemAppRules(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class StemAppPicker(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class StemAppRule(override val macAddress: MacAddress, val packageName: String): DeviceScreen

    @Serializable
    data class StemSwipeAction(override val macAddress: MacAddress, val packageName: String? = null): DeviceScreen

    @Serializable
    data class CameraControl(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class StemGestureSettings(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class CameraDiagnostics(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class AudioDiagnostics(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class LiveSignals(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data object OpenSourceLicenses: Screen

    @Serializable
    data class UpdateHearingTest(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class VersionInfo(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class BatteryHealth(override val macAddress: MacAddress): DeviceScreen

    @Serializable
    data class HearingProtection(
        override val macAddress: MacAddress
    ): DeviceScreen

    // Keep the serialized name so an upgrade can restore an old navigation stack.
    @Deprecated("Legacy saved navigation state only")
    @Serializable
    data object Purchase: Screen

    @Serializable
    data class Equalizer(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class LongPress(
        override val macAddress: MacAddress,
        val bud: String
    ): DeviceScreen

    @Serializable
    data class CallControl(
        override val macAddress: MacAddress,
        val action: String
    ): DeviceScreen

    @Serializable
    data class MicrophoneSettings(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data object ReleaseNotes: Screen {
        override val showTopBar: Boolean = false
    }

    @Serializable
    data class Recording(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data class Debug(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data object BLESettings: Screen

    @Serializable
    data class HeartRate(
        override val macAddress: MacAddress
    ): DeviceScreen

    @Serializable
    data object AppAccessibilitySettings: Screen

    @Serializable
    data object AppAppearance: Screen

    @Serializable
    data object IslandSettings: Screen

    @Serializable
    data object IslandCompactCustomize: Screen

    @Serializable
    data object IslandCompactSizeAndPosition: Screen

    @Serializable
    data object IslandExpandedCustomize: Screen

    @Serializable
    data object IslandExpandedSizeAndPosition: Screen
}

@Serializable
sealed interface DeviceScreen : Screen {
    val macAddress: MacAddress
}
