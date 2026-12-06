package me.kavishdevar.librepods.presentation.screens

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.screens.settings.PcControlsVisibility
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w448dp-h998dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class DeviceListConnectionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun emptyHomeOffersBluetoothSettings() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                DeviceListScreen(emptyMap(), {}, {}, {})
            }
        }
        compose.onNodeWithText(context.getString(R.string.device_list_empty_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.companion_open_bluetooth)).performClick()
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(context).nextStartedActivity.action)
    }

    @Test fun nearbyAndDisconnectedRowsAndIconsInvokeExplicitPhoneConnectionWithoutAPc() {
        fun pod(name: String, address: String, state: ConnectionState): AppleDevice {
            val bluetooth = mock(BluetoothDevice::class.java)
            `when`(bluetooth.address).thenReturn(address)
            `when`(bluetooth.name).thenReturn(name)
            return AppleDevice(ApplicationProvider.getApplicationContext(), mock(BluetoothAdapter::class.java), bluetooth, state)
        }
        val nearby = pod("Nearby AirPods", "AA:BB:CC:DD:EE:01", ConnectionState.AVAILABLE)
        val disconnected = pod("Saved AirPods", "AA:BB:CC:DD:EE:02", ConnectionState.DISCONNECTED)
        val connections = mutableListOf<AppleDevice>()
        var navigation = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                Box(Modifier.requiredSize(448.dp, 998.dp)) {
                    DeviceListScreen(mapOf(nearby.macAddress to nearby, disconnected.macAddress to disconnected),
                        navigateToAppSettings = {}, navigateToDevice = { navigation++ }, navigateToHeartRateScreen = {},
                        onConnectDevice = { connections += it })
                }
            }
        }
        for (showPc in listOf(false, true, false)) {
            compose.runOnIdle { PcControlsVisibility.set(ApplicationProvider.getApplicationContext(), showPc) }
            if (showPc) compose.onNodeWithText("Link PC").performScrollTo().assertIsDisplayed()
            else compose.onNodeWithText("Link PC").assertDoesNotExist()
            val context = ApplicationProvider.getApplicationContext<Application>()
            compose.onNodeWithText(context.getString(R.string.device_nearby)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.device_not_connected)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Nearby AirPods").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Connect Nearby AirPods", useUnmergedTree = true).performClick()
            compose.onNodeWithText("Saved AirPods").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Connect Saved AirPods", useUnmergedTree = true).performClick()
        }
        compose.runOnIdle {
            assertEquals(List(3) { listOf(nearby, nearby, disconnected, disconnected) }.flatten(), connections)
            assertEquals(0, navigation)
        }
    }
}
