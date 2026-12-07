/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import android.graphics.Bitmap
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import java.io.File
import java.util.Locale
import me.kavishdevar.librepods.core.data.apple.BatteryHealth
import me.kavishdevar.librepods.core.data.apple.BatteryHealthReport
import me.kavishdevar.librepods.core.data.apple.BatteryHealthTemperature
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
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
class BatteryHealthScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun showsChargeAndHealthForAllThreeComponents() {
        val left = BatteryHealthReport(
            cycleCount = 58,
            capacityDeciMah = 580,
            totalChargingSeconds = 477_531,
            wirelessChargingSeconds = 8_990,
            receivedAtEpochMillis = 1_796_462_692_000,
            temperature = BatteryHealthTemperature(9, 27, 38),
        )
        val right = left.copy(
            cycleCount = 57,
            totalChargingSeconds = 479_818,
            wirelessChargingSeconds = 8_965,
            temperature = BatteryHealthTemperature(10, 27, 37),
        )
        val case = left.copy(
            cycleCount = 22,
            capacityDeciMah = null,
            totalChargingSeconds = 232_920,
            wirelessChargingSeconds = 36_870,
            wirelessChargingFraction = 36_870.0 / 232_920,
            temperature = BatteryHealthTemperature(12, 24, 39),
        )
        val health = mutableStateOf(BatteryHealth(left = left, right = right, case = case))
        val caseBattery = Battery(BatteryComponent.CASE, 76, BatteryStatus.DISCONNECTED, observedAt = 1_796_462_692_000)
        val battery = mutableStateOf(setOf(
            Battery(BatteryComponent.LEFT, 0, BatteryStatus.NOT_CHARGING),
            Battery(BatteryComponent.RIGHT, 46, BatteryStatus.CHARGING),
            caseBattery,
        ))
        val dark = mutableStateOf(false)
        val chargeLimit = mutableStateOf(false)
        val chargeEdits = mutableListOf<Boolean>()
        compose.setContent {
            LibrePodsTheme(darkTheme = dark.value, designSystem = DesignSystem.Apple) {
                BatteryHealthScreen(health = health.value, battery = battery.value, onBack = {}) {
                    ChargingSettings(chargeLimit.value, optimizedChargeEnabled = true,
                        onOptimizedChargeChanged = { chargeEdits += it; chargeLimit.value = it },
                        cacheDisconnectedBattery = true)
                }
            }
        }

        val measure = MeasureFormat.getInstance(Locale.US, MeasureFormat.FormatWidth.SHORT)
        val leftDuration = measure.formatMeasures(
            Measure(5, MeasureUnit.DAY), Measure(12, MeasureUnit.HOUR), Measure(38, MeasureUnit.MINUTE),
        )
        val rightDuration = measure.formatMeasures(
            Measure(5, MeasureUnit.DAY), Measure(13, MeasureUnit.HOUR), Measure(16, MeasureUnit.MINUTE),
        )
        val caseTotal = measure.formatMeasures(
            Measure(2, MeasureUnit.DAY), Measure(16, MeasureUnit.HOUR), Measure(42, MeasureUnit.MINUTE),
        )
        val caseWireless = measure.formatMeasures(Measure(10, MeasureUnit.HOUR), Measure(14, MeasureUnit.MINUTE))
        val caseWirelessWithShare = "$caseWireless (15.8% of total)"

        compose.onNodeWithText("Charge level").assertIsDisplayed()
        compose.onNodeWithText("Left").assertIsDisplayed()
        compose.onNodeWithText("Right").assertIsDisplayed()
        compose.onNodeWithText("Case").assertIsDisplayed()
        compose.onNodeWithText("0%").assertIsDisplayed()
        compose.onNodeWithText("46%").assertIsDisplayed()
        compose.onNodeWithText("76%").assertIsDisplayed()
        compose.onNodeWithText("Charging").assertIsDisplayed()
        compose.onNodeWithText("Last seen").assertIsDisplayed()
        compose.onNodeWithText("Optimized Charge Limit").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(true), chargeEdits) }
        savePreview("earbud-light")

        compose.onNodeWithText("Left earbud").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("58").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("58 mAh").assertCountEquals(2)
        compose.onAllNodesWithText("Charge cycles").assertCountEquals(3)
        compose.onAllNodesWithText("Reported capacity").assertCountEquals(3)
        compose.onAllNodesWithText("Recorded temperatures").assertCountEquals(3)
        compose.onAllNodesWithText("Charging time").assertCountEquals(3)
        compose.onNodeWithText(leftDuration).performScrollTo().assertIsDisplayed()

        compose.onNodeWithText("Right earbud").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("57").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(rightDuration).performScrollTo().assertIsDisplayed()

        compose.onNodeWithText("Charging case").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("22").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Not reported yet").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(caseTotal).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Wireless charging").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(caseWirelessWithShare).performScrollTo().assertIsDisplayed()
        compose.onRoot().performTouchInput { swipeUp() }
        savePreview("light")

        compose.runOnIdle { dark.value = true }
        compose.onNodeWithText(caseWirelessWithShare).performScrollTo().assertIsDisplayed()
        savePreview("dark")

        compose.runOnIdle {
            health.value = health.value.copy(case = null)
            battery.value -= caseBattery
        }
        compose.onNodeWithText("No battery health report yet").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("22").assertDoesNotExist()
        compose.onNodeWithText(caseWirelessWithShare).assertDoesNotExist()
        compose.onAllNodesWithText("Charge cycles").assertCountEquals(2)
        compose.onNodeWithText("Unavailable").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Last seen").assertDoesNotExist()
        compose.onNodeWithText("76%").assertDoesNotExist()
    }

    private fun savePreview(theme: String) {
        compose.mainClock.advanceTimeBy(1500)
        compose.waitForIdle()
        val file = File("build/apple-glass-previews/battery-health-$theme.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { stream ->
            assertTrue(compose.onRoot().captureToImage().asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, stream))
        }
    }
}
