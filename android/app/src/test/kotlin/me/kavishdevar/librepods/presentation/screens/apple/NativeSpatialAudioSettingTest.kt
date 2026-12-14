/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import android.bluetooth.BluetoothSocket
import android.os.Bundle
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.Box
import me.kavishdevar.librepods.presentation.components.apple.audioSettingsSection
import me.kavishdevar.librepods.presentation.components.primitives.styledListSection
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.audio.NativeHeadTrackingController
import me.kavishdevar.librepods.audio.NativeHeadTrackingState
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.database.app.AppStateEntity
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository
import me.kavishdevar.librepods.shizuku.BridgeState
import me.kavishdevar.librepods.shizuku.ShizukuAudioClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeSpatialAudioSettingTest {
    @get:Rule val compose = createComposeRule()

    private fun report(enabled: Boolean = true) = Bundle().apply {
        putInt("version", 1); putBoolean("known", true); putBoolean("enabled", true)
        putBoolean("device_enabled", enabled); putBoolean("head_tracker_enabled", false)
        putBoolean("route_selected", true); putBoolean("fixed_supported", true); putString("reason", "ok")
    }

    @Test fun incompleteOrWrongVersionReportsCannotAuthorizeAChangeOrInventAnOffState() {
        for (key in listOf("known", "enabled", "device_enabled", "head_tracker_enabled")) {
            val value = report().apply { remove(key) }
            val state = FixedSpatialState.read(value)
            assertNull(key, state.checked)
            assertFalse(key, state.writable)
        }
        assertNull(FixedSpatialState.read(report().apply { putInt("version", 2) }).checked)
        assertFalse(FixedSpatialState.read(report().apply { remove("fixed_supported") }).writable)
        assertFalse(FixedSpatialState.read(report().apply { putBoolean("route_selected", false) }).writable)
        assertEquals(false, FixedSpatialState.read(report().apply { putBoolean("head_tracker_enabled", true) }).checked)
    }

    @Test fun anOffDeviceCanBeEnabledEvenWhenAndroidsCurrentEngineIsOff() {
        val state = FixedSpatialState.read(report(false).apply { putBoolean("enabled", false) })
        assertEquals(false, state.checked)
        assertTrue(state.writable)
        assertEquals("ok", state.reason)
        val disabled = FixedSpatialState.read(report(true).apply {
            putBoolean("enabled", false)
            putBoolean("fixed_supported", false)
            putString("reason", "global_disabled")
        })
        assertFalse(disabled.writable)
        assertEquals("global_disabled", disabled.reason)
    }

    @Test fun renderingDoesNotChangeAnythingAndTheLiveToggleCallsOnlyItsWriter() {
        val writes = mutableListOf<Boolean>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StyledList { item { index, count ->
                    SpatialAudioSettingContent(FixedSpatialState.read(report()), true, true, change = writes::add,
                        index = index, count = count)
                } }
            }
        }
        assertTrue(writes.isEmpty())
        compose.onNode(isToggleable()).assertIsOn().performClick()
        assertEquals(listOf(false), writes)
    }

    @Test fun rootIsRequestedOnlyFromTheExplicitFeatureAction() {
        var roots = 0
        val writes = mutableListOf<Boolean>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StyledList { item { index, count ->
                    SpatialAudioSettingContent(null, true, false, requestRoot = { roots++ }, change = writes::add,
                        index = index, count = count)
                } }
            }
        }
        assertEquals(0, roots)
        compose.onNodeWithText("Spatial Audio").performClick()
        assertEquals(1, roots)
        assertTrue(writes.isEmpty())
    }

    @Test fun headTrackingDistinguishesTheSavedChoiceFromLiveDelivery() {
        val enabled = NativeHeadTrackingState(enabled = true, calibrated = true, available = true, reason = "ok")
        val state = mutableStateOf(enabled)
        val writes = mutableListOf<Boolean>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StyledList {
                    NativeHeadTrackingSetting(state.value, connected = true, change = writes::add, setup = {})
                }
            }
        }
        compose.onNodeWithText("Waiting for compatible spatial audio.").assertIsDisplayed()
        compose.runOnIdle { state.value = enabled.copy(actualAudio = true, renderedSpatial = true, renderedTracking = false) }
        compose.onNodeWithText("For Tidal head tracking, start the Tidal Atmos helper.").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(externalMotionConnected = true) }
        compose.onNodeWithText("Waiting for the Atmos renderer to use head motion.").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(renderedTracking = true) }
        compose.onNodeWithText("Head tracking is active in the Atmos renderer.").assertIsDisplayed()
        compose.runOnIdle { state.value = enabled.copy(active = true) }
        compose.onNodeWithText("Sending head motion to Android.").assertIsDisplayed()
        assertTrue(writes.isEmpty())
    }

    @Test fun pendingChoiceStaysVisibleWhileDuplicateChangesAreDisabled() {
        var writes = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StyledList { item { index, count ->
                    SpatialAudioSettingContent(FixedSpatialState.read(report()), true, true,
                        busy = true, requested = false, change = { writes++ }, index = index, count = count)
                } }
            }
        }
        compose.onNode(isToggleable()).assertIsOff().assertIsNotEnabled()
        assertEquals(0, writes)
    }

    @Test fun unconfirmedCombinedStateOffersAnExplicitOffActionInsteadOfAFakeOffToggle() {
        val writes = mutableListOf<Boolean>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StyledList { item { index, count ->
                    SpatialAudioSettingContent(FixedSpatialState(null, true, "waiting_for_owner"), true, true,
                        change = writes::add, index = index, count = count)
                } }
            }
        }
        compose.onAllNodes(isToggleable()).assertCountEquals(0)
        compose.onNodeWithText("Turn off Spatial Audio").performClick()
        assertEquals(listOf(false), writes)
    }

    @Test fun aConnectedRootBridgeRefreshesItsRenderedRowAndReadbackWithoutDuplicatingSiblings() {
        val viewModel = mock(AppleViewModel::class.java)
        val socket = mock(BluetoothSocket::class.java)
        val address = "AA:BB:CC:DD:EE:FF"
        `when`(viewModel.connectionState).thenReturn(MutableStateFlow(ConnectionState.CONNECTED))
        `when`(viewModel.controlSession).thenReturn(MutableStateFlow(1L))
        `when`(viewModel.captureSpatialAudioOwner()).thenReturn(socket)
        `when`(viewModel.ownsSpatialAudio(socket)).thenReturn(true)
        `when`(viewModel.spatialAudioAddress).thenReturn(address)
        val bridge = MutableStateFlow(BridgeState())
        val enabled = AtomicBoolean(true)
        val writes = mutableListOf<Boolean>()
        val controller = mock(NativeHeadTrackingController::class.java)
        val head = MutableStateFlow(NativeHeadTrackingState())
        `when`(viewModel.headTrackingController).thenReturn(controller)
        `when`(controller.state).thenReturn(head)
        doAnswer {
            val choice = it.getArgument<Boolean>(0)
            writes += choice
            head.value = head.value.copy(spatialEnabled = choice, enabled = false)
            null
        }.`when`(controller).setSpatialEnabled(anyBoolean())
        mockConstruction(ShizukuAudioClient::class.java) { client, _ ->
            `when`(client.state).thenReturn(bridge)
            `when`(client.hasRootPrivileges).thenReturn(true)
            runBlocking {
                `when`(client.inspectSpatialAudio(eq(address) ?: address, anyCurrent())).thenAnswer { report(enabled.get()) }
                `when`(client.setFixedSpatialEnabled(eq(address) ?: address, anyBoolean(), anyCurrent())).thenAnswer {
                    val requested = it.getArgument<Boolean>(1)
                    writes += requested
                    enabled.set(requested)
                    report(requested).apply { putBoolean("applied", true) }
                }
            }
        }.use { clients ->
            compose.setContent {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    StyledList {
                        styledListItem(contentText = "Before spatial", onClick = null)
                        NativeSpatialAudioSetting(viewModel)
                        styledListItem(contentText = "After spatial", onClick = null)
                    }
                }
            }
            compose.onNodeWithText("Allow root access to control spatial audio on this phone.").assertIsDisplayed()
            compose.onAllNodes(isToggleable()).assertCountEquals(0)
            val client = clients.constructed().single()
            verify(client, never()).requestPermission()
            compose.runOnIdle {
                bridge.value = BridgeState(connected = true, backend = "root")
                head.value = NativeHeadTrackingState(spatialEnabled = true, spatialAvailable = true, spatialSupported = true)
            }
            awaitSpatialToggle(true)
            compose.onNode(isToggleable()).assertIsOn().assertIsEnabled()
            compose.onNodeWithText("Allow root access to control spatial audio on this phone.").assertDoesNotExist()
            assertSingleSpatialRows()
            compose.onNode(isToggleable()).performClick()
            awaitSpatialToggle(false)
            compose.onNode(isToggleable()).assertIsOff().assertIsEnabled()
            assertSingleSpatialRows()
            compose.onNode(isToggleable()).performClick()
            awaitSpatialToggle(true)
            compose.onNode(isToggleable()).assertIsOn().assertIsEnabled()
            assertEquals(listOf(false, true), writes)
            assertSingleSpatialRows()
            runBlocking {
                verify(client, never()).inspectSpatialAudio(eq(address) ?: address, anyCurrent())
                verify(client, never()).setFixedSpatialEnabled(eq(address) ?: address, anyBoolean(), anyCurrent())
            }
            compose.runOnIdle { bridge.value = BridgeState() }
            compose.onNodeWithText("Allow root access to control spatial audio on this phone.").assertDoesNotExist()
            compose.runOnIdle { bridge.value = BridgeState(connected = true, backend = "root") }
            awaitSpatialToggle(true)
            compose.onNode(isToggleable()).assertIsOn().assertIsEnabled()
            assertSingleSpatialRows()
            assertEquals(listOf(false, true), writes)
            verify(client, never()).requestPermission()
        }
    }

    @Test fun theRootExplanationStacksBelowItsTitleAt320dpWithLargerText() {
        val fontScale = mutableStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale.value)) {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    Box(Modifier.width(320.dp).testTag("spatial-rail")) {
                        StyledList { item { index, count ->
                            SpatialAudioSettingContent(null, true, false, change = {}, index = index, count = count)
                        } }
                    }
                }
            }
        }
        for (scale in listOf(1f, 1.6f)) {
            compose.runOnIdle { fontScale.value = scale }
            val title = compose.onNodeWithText("Spatial Audio", useUnmergedTree = true).assertIsDisplayed()
            val explanation = compose.onNodeWithText("Allow root access to control spatial audio on this phone.", useUnmergedTree = true)
                .assertIsDisplayed()
            val titleBounds = title.fetchSemanticsNode().boundsInRoot
            val descriptionBounds = explanation.fetchSemanticsNode().boundsInRoot
            val rail = compose.onNodeWithTag("spatial-rail").fetchSemanticsNode().boundsInRoot
            assertEquals(320f, rail.width, 0.5f)
            assertTrue("The explanation must sit below the complete title at scale $scale",
                descriptionBounds.top >= titleBounds.bottom - 0.5f)
            for (bounds in listOf(titleBounds, descriptionBounds)) {
                assertTrue(bounds.left >= rail.left - 0.5f && bounds.right <= rail.right + 0.5f)
                assertTrue(bounds.top >= rail.top - 0.5f && bounds.bottom <= rail.bottom + 0.5f)
            }
            val layouts = mutableListOf<TextLayoutResult>()
            title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue("The title must wrap as words, not a vertical stack of letters", layouts.single().lineCount in 1..2)
            for (node in listOf(title, explanation)) {
                val text = mutableListOf<TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(text) }
                for (layout in text) {
                    assertFalse("Text cannot lose lines at scale $scale", layout.multiParagraph.didExceedMaxLines)
                    assertTrue("Text bottom ${layout.getLineBottom(layout.lineCount - 1)} must fit height ${layout.size.height} at scale $scale",
                        layout.getLineBottom(layout.lineCount - 1) <= layout.size.height + 0.5f)
                    for (line in 0 until layout.lineCount) {
                        assertTrue("Line $line must fit width ${layout.size.width} at scale $scale",
                            layout.getLineLeft(line) >= -0.5f && layout.getLineRight(line) <= layout.size.width + 0.5f)
                    }
                }
            }
        }
    }

    @Test fun changingHeadTrackingRefreshesTheFixedModeWithoutReopeningItsScreen() {
        val viewModel = mock(AppleViewModel::class.java)
        val socket = mock(BluetoothSocket::class.java)
        val controller = mock(NativeHeadTrackingController::class.java)
        val head = MutableStateFlow(NativeHeadTrackingState(enabled = false, calibrated = true, available = true,
            spatialEnabled = true, spatialAvailable = true, spatialSupported = true))
        val nativeHead = AtomicBoolean(false)
        val address = "AA:BB:CC:DD:EE:FF"
        `when`(viewModel.connectionState).thenReturn(MutableStateFlow(ConnectionState.CONNECTED))
        `when`(viewModel.controlSession).thenReturn(MutableStateFlow(1L))
        `when`(viewModel.captureSpatialAudioOwner()).thenReturn(socket)
        `when`(viewModel.ownsSpatialAudio(socket)).thenReturn(true)
        `when`(viewModel.spatialAudioAddress).thenReturn(address)
        `when`(viewModel.headTrackingController).thenReturn(controller)
        `when`(controller.state).thenReturn(head)
        mockConstruction(ShizukuAudioClient::class.java) { client, _ ->
            `when`(client.state).thenReturn(MutableStateFlow(BridgeState(connected = true, backend = "root")))
            `when`(client.hasRootPrivileges).thenReturn(true)
            runBlocking {
                `when`(client.inspectSpatialAudio(eq(address) ?: address, anyCurrent())).thenAnswer {
                    report().apply { putBoolean("head_tracker_enabled", nativeHead.get()) }
                }
            }
        }.use {
            compose.setContent {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    StyledList { NativeSpatialAudioSetting(viewModel) }
                }
            }
            awaitSpatialToggle(true)
            compose.runOnIdle {
                nativeHead.set(true)
                head.value = head.value.copy(enabled = true)
            }
            awaitSpatialToggle(true)
            compose.onAllNodesWithText("Spatial Audio", useUnmergedTree = true).assertCountEquals(1)
            compose.runOnIdle {
                nativeHead.set(false)
                head.value = head.value.copy(enabled = false, spatialEnabled = false)
            }
            awaitSpatialToggle(false)
        }
    }

    @Test fun reconnectRebuildsTheKeyedSpatialRowsWithTheCurrentPrimary() {
        val viewModel = mock(AppleViewModel::class.java)
        val controller = mock(NativeHeadTrackingController::class.java)
        val head = NativeHeadTrackingState(spatialSupported = true, spatialAvailable = true, spatialEnabled = false)
        val link = MutableStateFlow(ConnectionState.CONNECTED)
        val primary = mutableStateOf<Int?>(2)
        `when`(viewModel.connectionState).thenReturn(link)
        `when`(viewModel.controlSession).thenReturn(MutableStateFlow(1L))
        `when`(viewModel.headTrackingController).thenReturn(controller)
        `when`(controller.state).thenReturn(MutableStateFlow(head))
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                val section = audioSettingsSection(
                    adaptiveVolumeCapability = false, conversationAwarenessCapability = false,
                    loudSoundReductionCapability = false, customEqCapability = false,
                    adaptiveVolumeChecked = false, onAdaptiveVolumeCheckedChange = {},
                    conversationAwarenessChecked = false, onConversationAwarenessCheckedChange = {},
                    loudSoundReductionChecked = false, onLoudSoundReductionCheckedChange = {},
                    navigateToEqualizer = {},
                    spatialAudioSection = nativeSpatialSection(
                        viewModel, head, primary.value != null, true, primary.value, {}, {}, { null },
                    ),
                )
                LazyColumn { styledListSection(requireNotNull(section)) }
            }
        }
        compose.onNodeWithText("right AirPod is now primary", substring = true).assertExists()
        compose.runOnIdle {
            link.value = ConnectionState.DISCONNECTED
            primary.value = null
        }
        compose.onAllNodesWithText("Connect your AirPods to this phone.").assertCountEquals(2)
        compose.runOnIdle {
            link.value = ConnectionState.CONNECTED
            primary.value = 1
        }
        compose.onNodeWithText("left AirPod is now primary", substring = true).assertExists()
        compose.onAllNodesWithText("Spatial Audio").assertCountEquals(1)
        compose.onAllNodesWithText("Head Tracking").assertCountEquals(1)
        verify(controller, never()).setSpatialEnabled(anyBoolean())
    }

    @Test fun aReadySpatialRowCanLeaveAndReenterTheViewportWithoutStartingAnotherRootClient() {
        val viewModel = mock(AppleViewModel::class.java)
        val socket = mock(BluetoothSocket::class.java)
        val controller = mock(NativeHeadTrackingController::class.java)
        val head = MutableStateFlow(NativeHeadTrackingState(spatialEnabled = true,
            spatialAvailable = true, spatialSupported = true))
        `when`(viewModel.connectionState).thenReturn(MutableStateFlow(ConnectionState.CONNECTED))
        `when`(viewModel.controlSession).thenReturn(MutableStateFlow(1L))
        `when`(viewModel.captureSpatialAudioOwner()).thenReturn(socket)
        `when`(viewModel.ownsSpatialAudio(socket)).thenReturn(true)
        `when`(viewModel.headTrackingController).thenReturn(controller)
        `when`(controller.state).thenReturn(head)
        val visible = mutableStateOf(true)
        mockConstruction(ShizukuAudioClient::class.java).use { clients ->
            compose.setContent {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    if (visible.value) StyledList { NativeSpatialAudioSetting(viewModel) }
                }
            }
            repeat(3) {
                awaitSpatialToggle(true)
                assertTrue("The existing controller supplies readiness without a second root connection",
                    clients.constructed().isEmpty())
                compose.runOnIdle { visible.value = false }
                compose.onAllNodes(isToggleable()).assertCountEquals(0)
                compose.runOnIdle { visible.value = true }
            }
            awaitSpatialToggle(true)
            compose.onNode(isToggleable()).performClick()
            verify(controller).setSpatialEnabled(false)
            assertTrue(clients.constructed().isEmpty())
        }
    }

    @Test fun deviceTrafficDoesNotRecomposeTheSpatialRowOrStartTheDiagnosticUiFlow() {
        val device = mock(AppleDevice::class.java)
        val aacp = mock(AACPManager::class.java)
        val connection = MutableStateFlow(ConnectionState.CONNECTED)
        val state = MutableStateFlow(AppleState(controlSession = 1))
        var socket: BluetoothSocket? = mock(BluetoothSocket::class.java)
        `when`(device.context).thenReturn(RuntimeEnvironment.getApplication())
        `when`(device.events).thenReturn(MutableSharedFlow<AppleEvent>())
        `when`(device.connectionState).thenReturn(connection)
        `when`(device.state).thenReturn(state)
        `when`(device.settings).thenReturn(MutableStateFlow(AppleSettings()))
        `when`(device.metadata).thenReturn(MutableStateFlow(AppleMetadata()))
        `when`(device.aacp).thenReturn(aacp)
        `when`(aacp.captureAudioSocket()).thenAnswer { socket }
        val app = mock(AppDataRepository::class.java)
        val appState = MutableStateFlow(AppStateEntity())
        val appSettings = MutableStateFlow(AppSettingsEntity())
        `when`(app.state).thenReturn(appState)
        `when`(app.settings).thenReturn(appSettings)
        val controller = mock(NativeHeadTrackingController::class.java)
        `when`(controller.state).thenReturn(MutableStateFlow(NativeHeadTrackingState(
            spatialEnabled = true, spatialAvailable = true, spatialSupported = true)))
        var rowCompositions = 0
        val viewModel = AppleViewModel(device, app, mock(RecordingRepository::class.java),
            mock(HeartRateRepository::class.java), headTrackingControllerProvider = {
                rowCompositions++
                controller
            })
        try {
            mockConstruction(ShizukuAudioClient::class.java) { client, _ ->
                `when`(client.state).thenReturn(MutableStateFlow(BridgeState()))
            }.use {
                compose.setContent {
                    LibrePodsTheme(designSystem = DesignSystem.Apple) {
                        StyledList { NativeSpatialAudioSetting(viewModel) }
                    }
                }
                awaitSpatialToggle(true)
                compose.waitForIdle()
                val settled = rowCompositions
                repeat(20) { tick ->
                    compose.runOnIdle {
                        state.value = state.value.copy(conversationAwarenessSequence = tick + 1L)
                    }
                    compose.waitForIdle()
                }
                assertEquals("Unrelated device reports must not invalidate the row", settled, rowCompositions)
                assertEquals("The full UI flow must not start its app-state join", 0, appState.subscriptionCount.value)
                assertEquals("The full UI flow must not start its preference join", 0, appSettings.subscriptionCount.value)
                // Session changes still refresh the exact connection owner and retire old actions.
                compose.runOnIdle {
                    socket = null
                    state.value = state.value.copy(controlSession = 2)
                }
                compose.onNode(isToggleable()).assertIsNotEnabled()
                assertTrue(rowCompositions > settled)
                compose.runOnIdle {
                    socket = mock(BluetoothSocket::class.java)
                    state.value = state.value.copy(controlSession = 3)
                }
                awaitSpatialToggle(true)
                compose.onNode(isToggleable()).performClick()
                verify(controller).setSpatialEnabled(false)
            }
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private fun assertSingleSpatialRows() {
        compose.onAllNodesWithText("Spatial Audio", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("Before spatial", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText("After spatial", useUnmergedTree = true).assertCountEquals(1)
    }

    private fun awaitSpatialToggle(checked: Boolean) {
        val state = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState,
            if (checked) ToggleableState.On else ToggleableState.Off)
        try {
            compose.waitUntil(5_000) {
                compose.onAllNodes(isToggleable() and state and isEnabled()).fetchSemanticsNodes().size == 1
            }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Expected enabled spatial toggle checked=$checked:\n${compose.onRoot(useUnmergedTree = true).printToString()}", timeout)
        }
    }

    private fun anyCurrent(): () -> Boolean = any<() -> Boolean>() ?: { true }
}
