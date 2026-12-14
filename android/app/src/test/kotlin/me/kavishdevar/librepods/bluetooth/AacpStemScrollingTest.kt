/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.bluetooth

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemPressBud
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.data.StemSwipeAction
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ConnectionState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [ProtocolReportSocketShadow::class])
class AacpStemScrollingTest {
    private val scrolling = AppleSettings(leftSinglePressAction = StemAction.DO_NOTHING,
        stemSwipeAction = StemSwipeAction.SCROLL_SCREEN)

    @Test fun scrollingUsesTheCapturedButtonSendSequenceAndRestoresTheComposedClickMask() = withTransport(scrolling) { device, socket, output ->
        assertTrue(context(device, socket, true))
        assertTrue(device.configureHoldActions(socket))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1), requests(output))
        for (bud in StemPressBud.entries) {
            assertEquals(StemAction.SCROLL_UP, device.hostStemAction(event(device, socket, StemPressType.SWIPE_UP, bud), "reader.app"))
            assertEquals(StemAction.SCROLL_DOWN, device.hostStemAction(event(device, socket, StemPressType.SWIPE_DOWN, bud), "reader.app"))
            assertEquals(StemAction.NEXT_TRACK, device.hostStemAction(event(device, socket, StemPressType.DOUBLE_PRESS, bud), "reader.app"))
            assertEquals(StemAction.CYCLE_NOISE_CONTROL_MODES, device.hostStemAction(event(device, socket, StemPressType.LONG_PRESS, bud), "reader.app"))
        }
        assertNull(device.hostStemAction(event(device, socket, StemPressType.SWIPE_UP), "other.app"))
        assertTrue(context(device, socket, false))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1, 5 to 0, 0x39 to 7), requests(output))
        assertNull(device.hostStemAction(event(device, socket, StemPressType.SWIPE_UP), "reader.app"))
        assertEquals(StemAction.DO_NOTHING, device.hostStemAction(event(device, socket, StemPressType.SINGLE_PRESS), "reader.app"))
    }

    @Test fun freshPro3SessionClearsUnknownForwardingEvenWithoutASavedScrollChoice() {
        for (model in listOf(AirPodsModel.AIRPODS_PRO_3, AirPodsModel.AIRPODS_PRO_2_USBC, AirPodsModel.UNKNOWN)) {
            withTransport(AppleSettings(), model) { device, socket, output ->
                assertTrue(device.configureHoldActions(socket))
                val expected = if (model == AirPodsModel.AIRPODS_PRO_3) listOf(5 to 0, 0x39 to 0) else listOf(0x39 to 0)
                assertEquals(expected, requests(output))
                assertFalse(device.stemGestureControlState.value.scrollingActive)
                assertEquals(StemSwipeAction.VOLUME, device.settings.value.stemSwipeAction)
            }
        }
    }

    @Test fun aFailedButtonClearCannotRunActionsAndTheSameContextCanRetrySafely() = withTransport(scrolling) { device, socket, output ->
        context(device, socket, true)
        device.configureHoldActions(socket)
        output.bytes.reset()
        output.failWrites = true
        assertFalse(context(device, socket, false))
        assertNull(device.stemGestureControlState.value.requestedButtonSend)
        assertFalse(device.stemGestureControlState.value.scrollingActive)
        assertNull(device.hostStemAction(event(device, socket, StemPressType.SINGLE_PRESS), "reader.app"))
        assertEquals(0, output.bytes.size())
        output.failWrites = false
        assertTrue(context(device, socket, false))
        assertEquals(listOf(5 to 0, 0x39 to 7), requests(output))
        assertEquals(false, device.stemGestureControlState.value.requestedButtonSend)
    }

    @Test fun unsupportedSavedScrollingNeverRequestsButtonSendAndCannotBeAssigned() =
        withTransport(scrolling, AirPodsModel.AIRPODS_PRO_2_USBC) { device, socket, output ->
            context(device, socket, true)
            assertTrue(device.configureHoldActions(socket))
            assertFalse(device.setStemSwipeAction(StemSwipeAction.SCROLL_SCREEN))
            assertEquals(listOf(0x39 to 7), requests(output))
            assertNull(device.hostStemAction(event(device, socket, StemPressType.SWIPE_UP), "reader.app"))
            assertFalse(device.stemGestureControlState.value.scrollingActive)
        }

    @Test fun aSocketRetiredDuringButtonEnableCannotPublishOrWriteToTheReplacement() = withTransport(scrolling) { device, socket, output ->
        context(device, socket, false)
        device.configureHoldActions(socket)
        output.bytes.reset()
        val replacement = socket()
        try {
            output.beforeWrite = { output.beforeWrite = { bind(device.aacp, replacement) } }
            assertFalse(context(device, socket, true))
            assertEquals(listOf(0x39 to 0, 5 to 1), requests(output))
            assertNull(device.stemGestureControlState.value.requestedButtonSend)
            assertFalse(device.stemGestureControlState.value.scrollingActive)
            assertNull(device.hostStemAction(event(device, socket, StemPressType.SWIPE_UP), "reader.app"))
            assertEquals(0, Shadow.extract<ProtocolReportSocketShadow>(replacement).output.bytes.size())
        } finally { replacement.close() }
    }

    @Test fun eitherSwapCompletionOrFreshRoleRearmsSavedActionsWithoutAcceptingQueuedSwipes() =
        withTransport(scrolling) { device, socket, output ->
            fun packet(code: Byte, vararg payload: Byte) =
                device.aacp.processPacket(byteArrayOf(4, 0, 4, 0, code, 0) + payload, socket)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            AACPManager::class.java.getDeclaredField("connectionScope").apply { isAccessible = true }
                .set(device.aacp, scope)
            val presses = mutableListOf<AppleEvent.StemPress>()
            scope.launch { device.events.collect { if (it is AppleEvent.StemPress) presses += it } }
            try {
                assertTrue(context(device, socket, true))
                assertTrue(device.configureHoldActions(socket))
                output.bytes.reset()
                packet(8, 1, 0, 0, 0)
                packet(8, 1, 1, 0, 0)
                assertTrue(context(device, socket, true))
                assertTrue(requests(output).isEmpty())
                packet(0x19, 3, 1)
                val old = presses.single()
                assertEquals(StemAction.SCROLL_UP, device.hostStemAction(old))
                packet(0x47)
                packet(0x48)
                assertTrue(device.state.value.stemPrimarySwitching)
                packet(0x19, 3, 1)
                assertEquals(1, presses.size)
                assertNull(device.hostStemAction(old))
                assertFalse(device.setLongPressAction("left", StemAction.DIGITAL_ASSISTANT))
                assertTrue(context(device, socket, true))
                assertTrue(requests(output).isEmpty())
                packet(0x49)
                packet(0x4a)
                packet(8, 2, 0, 1, 0)
                packet(0x19, 3, 1)
                val early = presses.last()
                assertFalse(early.configuredAtReceipt)
                repeat(2) { assertTrue(context(device, socket, true)) }
                assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1), requests(output))
                assertNull(device.hostStemAction(old))
                assertNull(device.hostStemAction(early))
                packet(0x19, 3, 2)
                val rebound = presses.last()
                assertEquals(StemAction.SCROLL_UP, device.hostStemAction(rebound))
                output.bytes.reset()
                // A short second swap completes between two service observations, with no completion opcode.
                packet(0x47)
                packet(8, 1, 0, 0, 0)
                assertFalse(device.state.value.stemPrimarySwitching)
                assertNull(device.hostStemAction(rebound))
                assertTrue(context(device, socket, true))
                assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1), requests(output))
                assertEquals(0L, device.state.value.stemOwnerGeneration)
                assertEquals(2L, device.state.value.stemActionGeneration)
            } finally { scope.cancel() }
        }

    @Test fun roleChangesDuringConfigurationDoNotAbandonTheConnectionOrPublishStaleActions() =
        withTransport(scrolling) { device, socket, output ->
            fun role(side: Byte) = device.aacp.processPacket(byteArrayOf(4, 0, 4, 0, 8, 0, side, 0, 0, 0), socket)
            role(1)
            assertTrue(context(device, socket, true))
            output.beforeWrite = { role(2) }
            assertTrue(device.configureHoldActions(socket))
            assertEquals(listOf(5 to 0), requests(output))
            assertFalse(device.stemGestureControlState.value.scrollingActive)
            role(1)
            assertEquals(2L, device.state.value.stemActionGeneration)
            output.bytes.reset()
            assertTrue(context(device, socket, true))
            assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1), requests(output))
            assertTrue(device.stemGestureControlState.value.scrollingActive)
        }

    private fun context(device: AppleDevice, socket: BluetoothSocket, available: Boolean): Boolean =
        device.updateStemGestureContext(true, false, null, socket, device.state.value.controlSession,
            foregroundAppPackage = "reader.app", scrollingAvailable = available)

    private fun event(device: AppleDevice, socket: BluetoothSocket, type: StemPressType,
                      bud: StemPressBud = StemPressBud.LEFT) = device.captureStemPress(socket, type, bud)

    private fun requests(output: ProtocolReportOutput): List<Pair<Int, Int>> =
        output.bytes.toByteArray().toList().chunked(11).map {
            assertEquals(11, it.size)
            (it[6].toInt() and 255) to (it[7].toInt() and 255)
        }

    private fun socket(): BluetoothSocket = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }

    private fun bind(manager: AACPManager, socket: BluetoothSocket) {
        AACPManager::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(manager, socket)
    }

    private fun withTransport(settings: AppleSettings, model: AirPodsModel = AirPodsModel.AIRPODS_PRO_3,
                              test: (AppleDevice, BluetoothSocket, ProtocolReportOutput) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val device = AppleDevice(context, adapter, adapter.getRemoteDevice("00:11:22:33:44:55"), ConnectionState.CONNECTED)
        device.loadInitialState(AppleState(), settings, AppleMetadata(model = model))
        val socket = socket()
        bind(device.aacp, socket)
        device.aacp.processPacket(byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d, 2, 0, 0, 0), socket)
        try { test(device, socket, Shadow.extract<ProtocolReportSocketShadow>(socket).output) }
        finally { device.aacp.disconnect(); socket.close() }
    }
}
