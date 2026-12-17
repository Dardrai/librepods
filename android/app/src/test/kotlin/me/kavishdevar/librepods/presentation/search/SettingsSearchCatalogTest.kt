/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.search

import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.presentation.navigation.Screen
import me.kavishdevar.librepods.presentation.navigation.openSearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchCatalogTest {
    private val address = MacAddress("02:00:00:00:00:01")

    private fun device(model: AirPodsModel, state: AppleState = AppleState()) =
        SettingsSearchDevice(address, AppleMetadata(model = model, version1 = "9B47"), state)

    private fun result(title: String, path: String = "", description: String = "") =
        SettingsSearchResult(SettingsSearchEntry(0, emptyList(), Screen.AppSettings), title, path, description)

    private fun find(query: String, vararg results: SettingsSearchResult) =
        searchSettings(results.toList(), query).map { it.title }

    @Test fun titlesComeBeforeDescriptions() {
        assertEquals(listOf("Volume Control", "Tone Volume", "Audio"), find("volume",
            result("Audio", description = "Changes the volume"), result("Tone Volume"), result("Volume Control"),
            result("Microphone")))
    }

    @Test fun aPathNarrowsTheSearchButFindsNothingAlone() {
        val compact = result("Opacity", "Island › Compact")
        val expanded = result("Opacity", "Island › Expanded")
        assertEquals(listOf(compact), searchSettings(listOf(expanded, compact), "opacity compact"))
        assertTrue(searchSettings(listOf(expanded, compact), "island").isEmpty())
    }

    @Test fun caseAccentsAndPunctuationDoNotMatter() {
        assertEquals(listOf("Lautstärke"), find("LAUTSTARKE", result("Lautstärke")))
        assertEquals(listOf("Open-source licenses"), find("open source", result("Open-source licenses")))
        assertTrue(find("  ", result("Volume")).isEmpty())
    }

    @Test fun onlySettingsOfTheseAirPodsAreListed() {
        val pro3 = deviceSearchEntries(device(AirPodsModel.AIRPODS_PRO_3)).map { it.title }
        assertTrue(R.string.battery_health_title in pro3)
        assertTrue(R.string.heart_rate in pro3)
        assertFalse("Shown only while Conversation Awareness is on", R.string.conversation_volume_first in pro3)
        assertFalse("Shown only once reported", R.string.charging_case_sounds in pro3)

        val unknown = deviceSearchEntries(device(AirPodsModel.UNKNOWN))
        assertFalse(unknown.any { it.title == R.string.battery_health_title })
        assertEquals(Screen.AppleScreen(address), unknown.single { it.title == R.string.optimized_charging }.destination)
    }

    @Test fun conversationLevelsFollowTheSwitch() {
        val id = ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG
        val on = AppleState(controlStates = mapOf(id to byteArrayOf(1)), liveControlReports = setOf(id))
        val titles = deviceSearchEntries(device(AirPodsModel.AIRPODS_PRO_3, on)).map { it.title }
        assertTrue(R.string.conversation_volume_first in titles)
    }

    @Test fun everySettingIsListedOnce() {
        for (model in AirPodsModel.entries) {
            val entries = deviceSearchEntries(device(model)) + appSearchEntries(appleIdentity = true)
            assertEquals(model.name, entries.size, entries.distinctBy { it.title to it.destination }.size)
        }
    }

    @Test fun aResultOpensAboveTheSearchOrReturnsToItsOpenPage() {
        val main = Screen.AppleScreen(address)
        val search = Screen.SettingsSearch(address)
        fun open(stack: MutableList<Screen>, destination: Screen, marksRow: Boolean): SettingsSearchTargets {
            val targets = SettingsSearchTargets()
            stack.openSearchResult(search, SettingsSearchResult(
                SettingsSearchEntry(0, emptyList(), destination, marksRow = marksRow), "Title", ""), targets)
            return targets
        }

        val deeper = mutableListOf<Screen>(Screen.DeviceList, main, search)
        assertEquals(null, open(deeper, Screen.Equalizer(address), marksRow = false).current)
        assertEquals(listOf(Screen.DeviceList, main, search, Screen.Equalizer(address)), deeper)

        val back = mutableListOf<Screen>(Screen.DeviceList, main, search)
        assertEquals("Title", open(back, main, marksRow = true).current?.label)
        assertEquals(listOf(Screen.DeviceList, main), back)
    }
}
