package me.kavishdevar.librepods.presentation.screens.settings

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w448dp-h998dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class BleSettingsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun onlySupportedScanSettingsCanBeEdited() {
        val edits = mutableListOf<Int>()
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            BLESettingsScreen(scanMode = 0, onScanModeChanged = { edits += it })
        } }
        compose.onNodeWithTag("styled-slider").assertDoesNotExist()
        val context = RuntimeEnvironment.getApplication()
        compose.onNodeWithText(context.getString(R.string.ble_report_delay)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.low_latency)).performScrollTo().performClick()
        assertEquals(listOf(2), edits)
    }
}
