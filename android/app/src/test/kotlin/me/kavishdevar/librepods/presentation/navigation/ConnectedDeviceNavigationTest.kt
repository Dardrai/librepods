package me.kavishdevar.librepods.presentation.navigation

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation3.runtime.NavBackStack
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ConnectedDeviceNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun freshConnectionsOpenOnlyFromTheListAndNeverOverrideBackOrFirmwareLinks() {
        val address = MacAddress("00:11:22:33:44:55")
        val device = mutableStateOf<MacAddress?>(address)
        val onboarding = mutableStateOf(true)
        val firmware = mutableStateOf<MacAddress?>(null)
        val stack = NavBackStack<Screen>(Screen.DeviceList)
        compose.setContent { AutoOpenConnectedDevice(stack, device.value, onboarding.value, firmware.value) }
        compose.runOnIdle {
            assertEquals(Screen.DeviceList, stack.last())
            onboarding.value = false
        }
        compose.runOnIdle {
            assertEquals(Screen.AppleScreen(address), stack.last())
            stack.removeAt(stack.lastIndex)
        }
        compose.runOnIdle { assertEquals(Screen.DeviceList, stack.last()) }
        for (page in listOf(Screen.AppSettings, Screen.ReleaseNotes, Screen.VersionInfo(address))) {
            compose.runOnIdle { device.value = null; stack.add(page) }
            compose.runOnIdle { device.value = address }
            compose.runOnIdle { assertEquals(page, stack.last()); stack.removeAt(stack.lastIndex) }
        }
        compose.runOnIdle { device.value = null; firmware.value = address }
        compose.runOnIdle { device.value = address }
        compose.runOnIdle { firmware.value = null }
        compose.runOnIdle { assertEquals(Screen.DeviceList, stack.last()) }
    }
}
