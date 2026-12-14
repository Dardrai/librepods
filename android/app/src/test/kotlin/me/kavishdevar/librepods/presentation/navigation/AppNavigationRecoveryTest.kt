package me.kavishdevar.librepods.presentation.navigation

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.navigation3.runtime.NavBackStack
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.cbor.Cbor
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.StemGestureControlState
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.database.app.AppStateEntity
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Exercises the actual graph and destination bodies, not transparent placeholder scenes. */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalSerializationApi::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w448dp-h998dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppNavigationRecoveryTest {
    @get:Rule val compose = createComposeRule()

    private val address = MacAddress("00:11:22:33:44:55")
    private val devices = mutableStateOf<Map<MacAddress, Device<*, *, *>>>(emptyMap())
    private lateinit var dispatcher: OnBackPressedDispatcher
    private var fallbackBacks = 0

    @Test fun restoredMissingDeviceHasVisibleContentAndBothBackPathsRemainUsable() {
        val saved = listOf<Screen>(Screen.DeviceList, Screen.AppleScreen(address), Screen.StemControls(address))
        val serializer = ListSerializer(Screen.serializer())
        val restored = Cbor.decodeFromByteArray(serializer, Cbor.encodeToByteArray(serializer, saved))
        val stack = NavBackStack(*restored.toTypedArray())
        showGraph(stack)
        assertMissingDeviceContentIsDrawn()
        compose.runOnIdle { assertEquals("An empty service map must preserve a restored route", saved, stack.toList()) }

        // Two queued taps from the same outgoing header must never pop its replacement.
        val oldHeaderClick = checkNotNull(backButton().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { oldHeaderClick(); oldHeaderClick() }
        advance(400)
        compose.runOnIdle { assertEquals(saved.dropLast(1), stack.toList()) }
        assertMissingDeviceContentIsDrawn()

        compose.runOnIdle { dispatcher.onBackPressed() }
        advance(400)
        assertDeviceList(stack)
        compose.runOnIdle { repeat(3) { dispatcher.onBackPressed() } }
        advance(400)
        compose.runOnIdle { assertEquals(3, fallbackBacks) }
        assertDeviceList(stack)

        // A recovered root must still navigate; rendering only a background is insufficient.
        compose.mainClock.autoAdvance = true
        compose.onNodeWithContentDescription(text(R.string.settings)).performClick()
        compose.onNodeWithText(text(R.string.appearance)).assertIsDisplayed()
        backButton().performClick()
        assertDeviceList(stack)
    }

    @Test fun headerAndSystemBackDuringForwardTransitionsDoNotLeaveAnEmptyScene() {
        val stack = NavBackStack<Screen>(Screen.DeviceList)
        showGraph(stack)
        compose.mainClock.autoAdvance = false

        repeat(3) {
            compose.onNodeWithContentDescription(text(R.string.settings)).performClick()
            advance(64)
            compose.runOnIdle { dispatcher.onBackPressed() }
            advance(400)
            assertDeviceList(stack)

            compose.onNodeWithContentDescription(text(R.string.settings)).performClick()
            advance(64)
            backButton().performClick()
            advance(400)
            assertDeviceList(stack)
        }
        compose.runOnIdle { assertEquals("No in-app back may fall through to activity exit", 0, fallbackBacks) }
    }

    @Test fun systemBackDuringAnAppEdgeDragSettlesAndAllowsTheNextMenuToOpen() {
        val stack = NavBackStack<Screen>(Screen.DeviceList, Screen.AppSettings, Screen.AppAppearance)
        showGraph(stack)
        compose.mainClock.autoAdvance = false
        val host = compose.onNodeWithTag("actual-navigation-host")
        host.performTouchInput {
            down(Offset(8f, height * .8f))
            moveBy(Offset(180f, 0f))
        }
        advance(32)
        compose.runOnIdle { dispatcher.onBackPressed() }
        host.performTouchInput { up() }
        advance(500)
        compose.runOnIdle { assertEquals(listOf(Screen.DeviceList, Screen.AppSettings), stack.toList()) }
        compose.onNodeWithText(text(R.string.appearance)).assertIsDisplayed().performClick()
        advance(400)
        compose.runOnIdle { assertEquals(Screen.AppAppearance, stack.last()) }
        backButton().performClick()
        advance(400)
        compose.onNodeWithText(text(R.string.appearance)).assertIsDisplayed()
        backButton().performClick()
        advance(400)
        assertDeviceList(stack)
    }

    @Test fun aTemporarilyMissingDeviceReappearsOnTheSavedScreenAndItsRetiredConnectionCannotPopIt() {
        val target = Screen.StemControls(address)
        val stack = NavBackStack<Screen>(Screen.DeviceList, Screen.AppleScreen(address), target)
        showGraph(stack)
        assertMissingDeviceContentIsDrawn()
        val oldConnection = MutableStateFlow(ConnectionState.CONNECTED)
        val oldDevice = device(oldConnection)
        compose.runOnIdle { devices.value = mapOf(address to oldDevice) }
        compose.onNodeWithText(text(R.string.stem_controls_title)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.stem_ui_unapplied)).assertIsDisplayed()
        compose.onNodeWithTag("stem-left-SINGLE_PRESS").assertIsDisplayed()
        compose.runOnIdle { assertEquals(target, stack.last()) }

        compose.runOnIdle { devices.value = emptyMap() }
        assertMissingDeviceContentIsDrawn()
        compose.runOnIdle { assertEquals(target, stack.last()) }
        compose.runOnIdle { devices.value = mapOf(address to oldDevice) }
        compose.onNodeWithTag("stem-left-SINGLE_PRESS").assertIsDisplayed()
        val newConnection = MutableStateFlow(ConnectionState.CONNECTED)
        val replacement = device(newConnection, StemGestureControlState(
            session = 1, eligible = true, requestedMask = 0, requestedButtonSend = false))
        compose.runOnIdle {
            // Replace and retire in one frame: the old collector has not been disposed by
            // recomposition yet, so it must consult the live map before unwinding this route.
            devices.value = mapOf(address to replacement)
            oldConnection.value = ConnectionState.DISCONNECTED
        }
        compose.waitForIdle()
        compose.onNodeWithTag("stem-left-SINGLE_PRESS").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.stem_ui_unapplied)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(target, stack.last()) }

        // The current connection's actual disconnect unwinds its pages once, without a receiver loop.
        compose.runOnIdle { newConnection.value = ConnectionState.DISCONNECTED }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(listOf(Screen.DeviceList), stack.toList()) }
        compose.onNodeWithText(text(R.string.app_name)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.settings)).assertIsDisplayed().performClick()
        compose.onNodeWithText(text(R.string.appearance)).assertIsDisplayed()
    }

    private fun showGraph(stack: NavBackStack<Screen>) {
        val repository = mock(AppDataRepository::class.java)
        `when`(repository.settings).thenReturn(MutableStateFlow(AppSettingsEntity(swipeAnywhereForBack = true)))
        `when`(repository.state).thenReturn(MutableStateFlow(AppStateEntity(hasCompletedOnboarding = true)))
        val application = mock(LibrePodsApplication::class.java)
        val baseContext = ApplicationProvider.getApplicationContext<Application>()
        `when`(application.applicationContext).thenReturn(application)
        `when`(application.getSharedPreferences(anyString(), anyInt())).thenAnswer { call ->
            baseContext.getSharedPreferences(call.getArgument(0), call.getArgument(1))
        }
        `when`(application.appDataRepository).thenReturn(repository)
        `when`(application.recordingRepository).thenReturn(mock(RecordingRepository::class.java))
        `when`(application.heartRateRepository).thenReturn(mock(HeartRateRepository::class.java))
        compose.setContent {
            // Keep the Activity in the context chain. Real destination screens resolve activity
            // result/navigation owners from it; only their application repository is substituted.
            val activityContext = LocalContext.current
            val context = remember(activityContext) {
                object : ContextWrapper(activityContext) {
                    override fun getApplicationContext(): Context = application
                }
            }
            val currentDispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            SideEffect { dispatcher = currentDispatcher }
            BackHandler { fallbackBacks++ }
            CompositionLocalProvider(LocalContext provides context) {
                LibrePodsTheme(designSystem = DesignSystem.Apple, darkTheme = true) {
                    Box(Modifier.fillMaxSize().testTag("actual-navigation-host")) {
                        AppNavGraph(stack, devices, refreshDeviceSettings = { DeviceSettingsRefreshResult.UNAVAILABLE })
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun device(
        connection: MutableStateFlow<ConnectionState>,
        controls: StemGestureControlState = StemGestureControlState(),
    ) = mock(AppleDevice::class.java).also {
        `when`(it.macAddress).thenReturn(address)
        `when`(it.connectionState).thenReturn(connection)
        `when`(it.stemGestureControlState).thenReturn(MutableStateFlow(controls))
        `when`(it.state).thenReturn(MutableStateFlow(AppleState(controlSession = 1)))
        `when`(it.settings).thenReturn(MutableStateFlow(AppleSettings()))
        `when`(it.metadata).thenReturn(MutableStateFlow(AppleMetadata(name = "AirPods Pro 3",
            model = AirPodsModel.AIRPODS_PRO_3, modelNumber = "A3063", version1 = "9B47")))
    }

    private fun assertMissingDeviceContentIsDrawn() {
        compose.onNodeWithText(text(R.string.airpods_not_connected)).assertIsDisplayed()
        val body = compose.onNodeWithText(text(R.string.airpods_not_connected_description)).assertIsDisplayed()
        val bitmap = body.captureToImage().asAndroidBitmap()
        var foregroundPixels = 0
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            if ((bitmap.getPixel(x, y) and 0x00ffffff) != 0) foregroundPixels++
        }
        assertTrue("The missing-device message must actually draw over the dark page", foregroundPixels > 20)
        backButton().assertIsDisplayed()
    }

    private fun assertDeviceList(stack: NavBackStack<Screen>) {
        compose.runOnIdle { assertEquals(listOf(Screen.DeviceList), stack.toList()) }
        compose.onNodeWithText(text(R.string.device_list_empty_title)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.settings)).assertIsDisplayed()
    }

    private fun backButton() = compose.onNodeWithContentDescription("Back")
    private fun advance(milliseconds: Long) {
        // Android measure/layout and queued snapshot applies are not driven by one large
        // Compose clock jump. Flush them between frames while preserving the requested duration.
        compose.runOnIdle { Snapshot.sendApplyNotifications() }
        var remaining = milliseconds
        while (remaining > 0) {
            val frame = minOf(16L, remaining)
            compose.mainClock.advanceTimeBy(frame)
            compose.waitForIdle()
            remaining -= frame
        }
    }
    private fun text(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)
}
