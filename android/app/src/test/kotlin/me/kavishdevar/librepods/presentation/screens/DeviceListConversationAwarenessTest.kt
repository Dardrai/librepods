package me.kavishdevar.librepods.presentation.screens

import android.app.Application
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.`when`
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w448dp-h998dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class DeviceListConversationAwarenessTest {
    @get:Rule val compose = createComposeRule()

    private val address = MacAddress("00:11:22:33:44:55")

    @Test fun materialWaitsForModeOnProOneWithoutConversationAwareness() = homeListeningMode(DesignSystem.Material)
    @Test fun appleWaitsForModeOnProOneWithoutConversationAwareness() = homeListeningMode(DesignSystem.Apple)

    private fun homeListeningMode(design: DesignSystem) {
        val metadata = AppleMetadata(name = "AirPods Pro", model = AirPodsModel.AIRPODS_PRO_1, modelNumber = "A2084")
        val states = MutableStateFlow(AppleState())
        val device = connectedAirPods(metadata, states)
        compose.setContent {
            LibrePodsTheme(designSystem = design) {
                DeviceListScreen(mapOf(address to device), {}, {}, {})
            }
        }
        val context = ApplicationProvider.getApplicationContext<Application>()
        val waiting = context.getString(R.string.listening_mode_reading)
        compose.onNodeWithText(waiting).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            states.value = AppleState(controlStates = mapOf(ControlCommandIdentifier.LISTENING_MODE to byteArrayOf(2)))
        }
        compose.onNodeWithContentDescription(context.getString(R.string.noise_cancellation), useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.off), useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.conversation_awareness)).assertDoesNotExist()
        compose.runOnIdle { states.value = AppleState() }
        compose.onNodeWithText(waiting).assertExists()
    }

    @Test fun tappingTheLiveDeviceToggleInvertsTheSilentChoiceInsteadOfTheOlderReport() {
        val id = ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG
        val states = MutableStateFlow(AppleState())
        val sent = AtomicReference<Boolean?>()
        val device = connectedAirPods(
            AppleMetadata(name = "AirPods Pro 3", model = AirPodsModel.AIRPODS_PRO_3, modelNumber = "A3063"), states,
        )
        val controls = mock(AACPManager::class.java)
        `when`(device.aacp).thenReturn(controls)
        doAnswer { call -> sent.set(call.getArgument<ByteArray>(1).single() == 1.toByte()); true }
            .`when`(controls).queueUiControl(eq(id) ?: id, any(ByteArray::class.java) ?: byteArrayOf())
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Material) {
                DeviceListScreen(mapOf(address to device), {}, {}, {})
            }
        }
        val label = ApplicationProvider.getApplicationContext<Application>().getString(R.string.conversation_awareness)
        for (requested in listOf(1, 2)) {
            compose.runOnIdle {
                sent.set(null)
                states.value = AppleState(controlStates = mapOf(id to byteArrayOf((3 - requested).toByte())),
                    requestedControls = mapOf(id to byteArrayOf(requested.toByte())))
            }
            compose.onNodeWithText(label).performScrollTo().performTouchInput { click() }
            compose.waitUntil(2_000) { sent.get() != null }
            assertEquals(requested != 1, sent.get())
        }
    }

    private fun connectedAirPods(metadata: AppleMetadata, states: MutableStateFlow<AppleState>) =
        mock(AppleDevice::class.java).also { device ->
            `when`(device.macAddress).thenReturn(address)
            `when`(device.state).thenReturn(states)
            `when`(device.settings).thenReturn(MutableStateFlow(AppleSettings()))
            `when`(device.connectionState).thenReturn(MutableStateFlow(ConnectionState.CONNECTED))
            `when`(device.metadata).thenReturn(MutableStateFlow(metadata))
        }
}
