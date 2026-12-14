/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.presentation.components.apple.BatteryView
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.utils.BatteryReadings
import me.kavishdevar.librepods.presentation.utils.createAirPodsBatteryRichText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS")
class BatterySummaryTest {
    @get:Rule val compose = createComposeRule()
    private val left = Battery(BatteryComponent.LEFT, 0, BatteryStatus.NOT_CHARGING)
    private val right = left.copy(component = BatteryComponent.RIGHT, level = 2)

    @Test fun listAndDetailsShowOnlyObservedComponentsIncludingAnEmptyBud() {
        val spec = AirPodsSpecs.getSpec(AirPodsModel.AIRPODS_PRO_3)
        val readings = mutableStateOf(setOf(left))
        var summary = ""
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                summary = createAirPodsBatteryRichText(readings.value, spec).text.text
                BatteryView(readings.value, spec.primaryImageRes, spec.caseImageRes)
            }
        }
        fun check(vararg levels: Int) {
            compose.runOnIdle {
                assertEquals(levels.toList(), Regex("""(\d+)%""").findAll(summary).map { it.groupValues[1].toInt() }.toList())
            }
            levels.forEach { compose.onNodeWithText("$it%", substring = true).assertExists() }
        }
        check(0)
        readings.value = setOf(left, right)
        check(0, 2)
        readings.value = setOf(left.copy(level = 3), right)
        check(2)
        readings.value = setOf(left.copy(component = BatteryComponent.CASE, level = 62))
        check(62)
        readings.value = setOf(Battery(BatteryComponent.LEFT, 0, BatteryStatus.DISCONNECTED))
        check()
        compose.onNodeWithText("0%", substring = true).assertDoesNotExist()
    }

    @Test fun notificationDoesNotPresentCacheOrMissingReadingsAsCurrent() {
        val context = RuntimeEnvironment.getApplication()
        val case = left.copy(component = BatteryComponent.CASE, level = 56, present = false)
        val unknown = right.copy(status = BatteryStatus.UNKNOWN)
        assertEquals("Left 0%", BatteryReadings(setOf(left, case, unknown)).notificationText(context))
        assertEquals("Unavailable", BatteryReadings(setOf(case, unknown)).notificationText(context))
        assertEquals("48%", BatteryReadings(setOf(left.copy(component = BatteryComponent.HEADSET, level = 48))).notificationText(context))
    }

    @Test fun noGuessingWhenStatusOrObservationIsMissingOrAmbiguous() {
        for (invalid in listOf(left.copy(level = 255), left.copy(status = BatteryStatus.UNKNOWN),
            left.copy(observedAt = null), left.copy(observedAt = -1))) {
            assertNull(BatteryReadings(setOf(invalid)).left)
        }
        assertNull(BatteryReadings(setOf(left, left.copy(level = 9))).left)
        assertNull(BatteryReadings(setOf(left.copy(level = 6), right)).combined)
        assertNull(BatteryReadings(setOf(left.copy(level = 2, status = BatteryStatus.CHARGING), right)).combined)
        val stale = left.copy(present = false, level = 2, status = BatteryStatus.CHARGING)
        val view = BatteryReadings(setOf(stale, right))
        assertEquals(stale.copy(status = BatteryStatus.DISCONNECTED), view.left)
        assertNull(view.combined)
    }
}
