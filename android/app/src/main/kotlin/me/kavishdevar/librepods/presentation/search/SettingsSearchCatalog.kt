/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.search

import androidx.annotation.StringRes
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.data.StemSwipeAction
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.effectiveControl
import me.kavishdevar.librepods.core.devices.supportsCallControls
import me.kavishdevar.librepods.presentation.navigation.Screen
import java.text.Normalizer
import java.util.Locale

/**
 * One searchable setting.
 *
 * @param path the pages and sections above the setting, outermost first
 * @param marksRow whether [destination] has a row with the title of this entry; false for whole pages
 */
internal data class SettingsSearchEntry(
    @param:StringRes val title: Int,
    val path: List<Int>,
    val destination: Screen,
    @param:StringRes val description: Int? = null,
    val marksRow: Boolean = true,
)

/** What decides which settings the connected AirPods have. */
internal data class SettingsSearchDevice(
    val address: MacAddress,
    val metadata: AppleMetadata,
    val state: AppleState = AppleState(),
    val settings: AppleSettings = AppleSettings(),
    val gameMode: Boolean = false,
    val spatialAudio: Boolean = false,
    val headTracking: Boolean = false,
    val swipeActions: Boolean = false,
    val recorder: Boolean = false,
)

private class EntryList {
    val entries = mutableListOf<SettingsSearchEntry>()

    fun page(title: Int, destination: Screen, vararg path: Int) {
        entries += SettingsSearchEntry(title, path.toList(), destination, marksRow = false)
    }

    fun row(title: Int, destination: Screen, vararg path: Int, description: Int? = null) {
        entries += SettingsSearchEntry(title, path.toList(), destination, description)
    }
}

/** The settings of these AirPods. Conditions follow the pages that show the rows. */
internal fun deviceSearchEntries(device: SettingsSearchDevice): List<SettingsSearchEntry> = EntryList().apply {
    val capabilities = AirPodsSpecs.getSpec(device.metadata.model).baseCapabilities
    val firmware = device.metadata.firmwareMajor ?: 0
    val address = device.address
    val main = Screen.AppleScreen(address)

    batteryEntries(device, main)
    if (BaseCapability.LISTENING_MODE in capabilities) row(R.string.noise_control, main)
    if (BaseCapability.LOUD_SOUND_REDUCTION in capabilities &&
        (firmware >= 8 || ControlCommandIdentifier.ALLOW_OFF_OPTION in device.state.liveControlReports))
        row(R.string.off_listening_mode, main, description = R.string.off_listening_mode_description)
    audioEntries(device, capabilities, firmware, main)
    hearingEntries(capabilities, address)
    if (BaseCapability.HRM in capabilities) {
        page(R.string.heart_rate, Screen.HeartRate(address))
        row(R.string.heart_rate_alert, Screen.HeartRate(address), R.string.heart_rate)
    }
    stemEntries(device, capabilities, main)

    page(R.string.microphone_mode, Screen.MicrophoneSettings(address), R.string.microphone)
    if (device.recorder) page(R.string.recorder, Screen.Recording(address), R.string.microphone)

    val connection = R.string.airpods_connection_settings
    row(R.string.ear_detection, main, connection)
    row(R.string.pause_when_removed, main, connection)
    row(R.string.automatically_connect, main, connection, description = R.string.automatically_connect_description)
    row(R.string.show_island_popup, main, connection, description = R.string.show_island_popup_description)
    if (BaseCapability.SLEEP_DETECTION in capabilities) row(R.string.sleep_detection, main, connection)

    if (BaseCapability.HEAD_GESTURES in capabilities) page(R.string.head_gestures, Screen.HeadTracking(address))
    accessibilityEntries(device, address)

    page(R.string.name, Screen.Rename(address), R.string.about)
    page(if (device.metadata.model != AirPodsModel.UNKNOWN) R.string.firmware_update_status else R.string.version,
        Screen.VersionInfo(address), R.string.about)
}.entries

private fun EntryList.batteryEntries(device: SettingsSearchDevice, main: Screen) {
    val health = Screen.BatteryHealth(device.address)
    val hasHealthPage = device.metadata.model == AirPodsModel.AIRPODS_PRO_3
    if (hasHealthPage) page(R.string.battery_health_title, health)
    val owner = if (hasHealthPage) health else main
    val path = if (hasHealthPage) intArrayOf(R.string.battery_health_title, R.string.battery_charging_settings)
        else intArrayOf(R.string.battery_charging_settings)
    row(R.string.optimized_charging, owner, *path, description = R.string.optimized_charging_description)
    row(R.string.keep_disconnected_battery, owner, *path, description = R.string.keep_disconnected_battery_description)
}

private fun EntryList.audioEntries(
    device: SettingsSearchDevice, capabilities: Set<BaseCapability>, firmware: Int, main: Screen,
) {
    val audio = R.string.audio
    if (device.spatialAudio) {
        row(R.string.quick_settings_spatial_audio, main, audio)
        if (device.headTracking) row(R.string.spatial_calibration_title, main, audio)
    }
    if (device.gameMode) row(R.string.native_game_mode, main, audio, description = R.string.native_game_mode_description)
    if (BaseCapability.ADAPTIVE_VOLUME in capabilities)
        row(R.string.personalized_volume, main, audio, description = R.string.personalized_volume_description)
    if (BaseCapability.LOUD_SOUND_REDUCTION in capabilities)
        row(R.string.loud_sound_reduction, main, audio, description = R.string.loud_sound_reduction_description)
    if (device.metadata.model == AirPodsModel.AIRPODS_PRO_3 && (firmware >= 9 || device.state.customEqReported))
        page(R.string.equalizer, Screen.Equalizer(device.address), audio)
    if (BaseCapability.CONVERSATION_AWARENESS !in capabilities) return
    row(R.string.conversation_awareness, main, audio, description = R.string.conversation_awareness_description)
    val aware = device.state.effectiveControl(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG, device.settings)
    if (aware?.firstOrNull() == 1.toByte()) {
        val speaking = R.string.conversation_playback
        row(R.string.conversation_awareness_pause_music, main, speaking,
            description = R.string.conversation_awareness_pause_music_description)
        row(R.string.relative_conversation_awareness_volume, main, speaking,
            description = R.string.relative_conversation_awareness_volume_description)
        row(R.string.conversation_volume_first, main, speaking)
        row(R.string.conversation_volume_second, main, speaking)
    }
}

private fun EntryList.hearingEntries(capabilities: Set<BaseCapability>, address: MacAddress) {
    val health = R.string.hearing_health
    if (BaseCapability.PPE in capabilities) {
        val protection = Screen.HearingProtection(address)
        page(R.string.hearing_protection, protection, health)
        row(R.string.ppe, protection, health, R.string.hearing_protection)
    }
    if (BaseCapability.HEARING_AID !in capabilities) return
    val aid = R.string.hearing_aid
    val adjustments = Screen.HearingAidAdjustments(address)
    page(aid, Screen.HearingAid(address), health)
    row(R.string.media_assist, Screen.HearingAid(address), health, aid)
    page(R.string.update_hearing_test, Screen.UpdateHearingTest(address), health, aid)
    page(R.string.adjustments, adjustments, health, aid)
    for (title in listOf(R.string.amplification, R.string.swipe_to_control_amplification, R.string.balance,
        R.string.tone, R.string.ambient_noise_reduction, R.string.own_voice_amplification, R.string.conversation_boost))
        row(title, adjustments, aid, R.string.adjustments)
}

private fun EntryList.stemEntries(device: SettingsSearchDevice, capabilities: Set<BaseCapability>, main: Screen) {
    val address = device.address
    val hasStemPage = BaseCapability.STEM_CONFIG in capabilities
    val stem = R.string.stem_controls_title
    if (hasStemPage) {
        val controls = Screen.StemControls(address)
        page(stem, controls)
        row(R.string.stem_press_hold, controls, stem)
        page(R.string.stem_app_rules_title, Screen.StemAppRules(address), stem)
        if (device.swipeActions || device.settings.stemSwipeAction == StemSwipeAction.SCROLL_SCREEN)
            page(R.string.stem_swipe_action_title, Screen.StemSwipeAction(address), stem)
        page(R.string.stem_camera_title, Screen.CameraControl(address), stem)
        if (device.metadata.supportsCallControls()) row(R.string.hang_up, controls, stem, R.string.call_controls)
    } else if (device.metadata.supportsCallControls()) row(R.string.hang_up, main, R.string.call_controls)

    val gestures = if (hasStemPage) Screen.StemGestureSettings(address) else Screen.Accessibility(address)
    val path = if (hasStemPage) intArrayOf(stem, R.string.stem_press_swipe_settings) else intArrayOf(R.string.accessibility)
    row(R.string.press_speed, gestures, *path, description = R.string.press_speed_description)
    row(R.string.press_and_hold_duration, gestures, *path, description = R.string.press_and_hold_duration_description)
    if (BaseCapability.SWIPE_FOR_VOLUME in capabilities) {
        row(R.string.volume_control, gestures, *path, description = R.string.volume_control_description)
        row(R.string.volume_swipe_speed, gestures, *path, description = R.string.volume_swipe_speed_description)
    }
}

private fun EntryList.accessibilityEntries(device: SettingsSearchDevice, address: MacAddress) {
    val title = R.string.accessibility
    val accessibility = Screen.Accessibility(address)
    page(title, accessibility)
    row(R.string.noise_cancellation_single_airpod, accessibility, title,
        description = R.string.noise_cancellation_single_airpod_description)
    row(R.string.tone_volume, accessibility, title, description = R.string.tone_volume_description)
    if (device.state.effectiveControl(ControlCommandIdentifier.IN_CASE_TONE_CONFIG, device.settings) != null)
        row(R.string.charging_case_sounds, accessibility, title)
    page(R.string.headphone_accommodations, Screen.HeadphoneAccommodations(address), title)
    page(R.string.transparency_mode, Screen.TransparencyCustomization(address), title, R.string.headphone_accommodations)
}

/** The settings of the app itself. */
internal fun appSearchEntries(appleIdentity: Boolean): List<SettingsSearchEntry> = EntryList().apply {
    val settings = R.string.settings
    val appearance = R.string.appearance
    page(appearance, Screen.AppAppearance, settings)
    row(R.string.color_mode, Screen.AppAppearance, settings, appearance)
    row(R.string.design_system, Screen.AppAppearance, settings, appearance)
    row(R.string.font, Screen.AppAppearance, settings, appearance)
    page(R.string.accessibility, Screen.AppAccessibilitySettings, settings)
    row(R.string.differentiate_without_color, Screen.AppAccessibilitySettings, settings, R.string.accessibility)

    row(R.string.quick_settings_title, Screen.AppSettings, settings)
    val island = R.string.island_settings
    page(island, Screen.IslandSettings, settings)
    row(R.string.default_style, Screen.IslandSettings, settings, island)
    row(R.string.keep_compact_island_visible, Screen.IslandSettings, settings, island)
    row(R.string.listening_mode_controls, Screen.IslandExpandedCustomize, settings, island, R.string.expanded)
    for ((style, size, customize) in listOf(
        Triple(R.string.expanded, Screen.IslandExpandedSizeAndPosition, Screen.IslandExpandedCustomize),
        Triple(R.string.compact, Screen.IslandCompactSizeAndPosition, Screen.IslandCompactCustomize))) {
        page(R.string.size_and_position, size, island, style)
        row(R.string.opacity, customize, island, style)
        row(R.string.battery_style, customize, island, style)
    }

    row(R.string.swipe_anywhere_to_go_back, Screen.AppSettings, settings)
    row(R.string.use_highest_refresh_rate, Screen.AppSettings, settings)
    row(R.string.bluetooth_access, Screen.AppSettings, settings, description = R.string.bluetooth_access_description)
    if (appleIdentity) row(R.string.act_as_an_apple_device, Screen.AppSettings, settings,
        description = R.string.act_as_an_apple_device_description)
    row(R.string.enable_debug_mode, Screen.AppSettings, settings, description = R.string.debug_mode_description)
    page(R.string.ble_settings, Screen.BLESettings, settings)
    row(R.string.scanMode, Screen.BLESettings, settings, R.string.ble_settings)
    page(R.string.open_source_licenses, Screen.OpenSourceLicenses, settings)
    row(R.string.reset_app_settings, Screen.AppSettings, settings, description = R.string.reset_app_settings_description)
}.entries

/** An entry in the language of the app. */
internal data class SettingsSearchResult(
    val entry: SettingsSearchEntry,
    val title: String,
    val path: String,
    val description: String = "",
)

/**
 * Entries that have every word of the query, best first. A word can be in the title, the description or
 * the path, but a setting is not found by its path alone: "Island" would otherwise list that whole page.
 */
internal fun searchSettings(results: List<SettingsSearchResult>, query: String): List<SettingsSearchResult> {
    val words = query.searchText().split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyList()
    return results.mapNotNull { result -> result.rank(words)?.let { it to result } }
        .sortedBy { it.first }.map { it.second }
}

private fun SettingsSearchResult.rank(words: List<String>): Int? {
    val title = title.searchText()
    val description = description.searchText()
    val path = path.searchText()
    return when {
        words.any { it !in title && it !in description && it !in path } -> null
        words.none { it in title || it in description } -> null
        title.startsWith(words.joinToString(" ")) -> 0
        words.all { word -> title.split(' ').any { it.startsWith(word) } } -> 1
        words.all { it in title } -> 2
        words.any { it in title } -> 3
        else -> 4
    }
}

private val marks = Regex("\\p{M}+")
private val separators = Regex("[^\\p{L}\\p{N}]+")

/** Lower case, without accents and punctuation, so "Lautstarke" finds "Lautstärke". */
private fun String.searchText(): String = Normalizer.normalize(this, Normalizer.Form.NFD)
    .replace(marks, "").lowercase(Locale.ROOT).replace(separators, " ").trim()
