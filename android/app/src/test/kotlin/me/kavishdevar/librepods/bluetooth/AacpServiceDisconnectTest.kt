/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.bluetooth

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTManager
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.data.StemSwipeAction
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class, shadows = [ProtocolReportSocketShadow::class])
class AacpServiceDisconnectTest {
    private val request = byteArrayOf(2, 0, 4, 0, 0, 0)
    private val response = byteArrayOf(3, 0, 4, 0, 0, 0)

    @Test fun delayedExplicitCloseCannotRetireTheNewSettingsSession() = withTransport { fixture ->
        val device = fixture.device
        val manager = device.aacp
        val att = mock(ATTManager::class.java)
        AppleDevice::class.java.getDeclaredField("att").apply { isAccessible = true }.set(device, att)
        val replacement = socket()
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.shadow.onClose = { closing.countDown(); release.await(5, TimeUnit.SECONDS) }
        val retiring = thread { device.disconnectControl() }
        try {
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            assertEquals(ConnectionState.DISCONNECTED, device.connectionState.value)
            bind(manager, replacement)
            assertTrue(device.connect())
            reportInitialMode(manager, replacement)
            accept(manager, replacement, completed = true)
            release.countDown()
            retiring.join(2_000)
            assertFalse(retiring.isAlive)
            verify(att).disconnect()
            assertEquals(ConnectionState.CONNECTED, device.connectionState.value)
            assertEquals(2L, device.state.value.controlSession)
            assertSame(replacement, settingsSocket(manager))
        } finally {
            release.countDown()
            retiring.join(2_000)
            manager.disconnect(replacement)
            replacement.close()
        }
    }

    @Test fun primaryDiscoveryNeverHoldsTheManagerWhileWaitingForASettingsWrite() {
        for (indication in listOf(byteArrayOf(4, 0, 4, 0, 0x47, 0), byteArrayOf(4, 0, 4, 0, 8, 0, 2, 0, 0, 0))) {
            withTransport { fixture ->
                val device = fixture.device
                val manager = device.aacp
                val socket = fixture.socket
                shadowOf(device.bluetoothDevice).setBondState(BluetoothDevice.BOND_BONDED)
                device.loadInitialState(device.state.value, AppleSettings(), AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3))
                reportInitialMode(manager, socket)
                manager.processPacket(byteArrayOf(4, 0, 4, 0, 8, 0, 1, 0, 0, 0), socket)
                assertTrue(manager.beginFirmwareSession())
                // Discovery of a downstream endpoint forces a synchronous sync on the next primary change.
                manager.processPacket(byteArrayOf(4, 0, 4, 0, 0x4f, 0, 8, 0, 0, 0x17, 0, 2, 0, 1, 0, 1), socket)
                fixture.shadow.output.bytes.reset()
                val failure = AtomicReference<Throwable?>()
                val swap = thread(start = false) {
                    try { manager.processPacket(indication, socket) }
                    catch (error: Throwable) { failure.set(error) }
                }
                val available = CountDownLatch(1)
                try {
                    synchronized(socket) {
                        // Class loading can briefly block the thread on a different monitor.
                        val threads = ManagementFactory.getThreadMXBean()
                        val socketId = System.identityHashCode(socket)
                        val ownerId = Thread.currentThread().threadId()
                        fun waitingForSocket(): Boolean {
                            val info = threads.getThreadInfo(swap.threadId()) ?: return false
                            return info.threadState == Thread.State.BLOCKED && info.lockOwnerId == ownerId &&
                                info.lockInfo?.identityHashCode == socketId
                        }
                        swap.start()
                        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                        while (swap.isAlive && !waitingForSocket() && System.nanoTime() < until) Thread.sleep(1)
                        assertTrue("Role change must wait on the settings socket", waitingForSocket())
                        // Probe from a third thread so a regression fails with a timeout instead of deadlocking the suite.
                        thread { synchronized(manager) { available.countDown() } }
                        assertTrue("Role change held the manager while waiting for the socket", available.await(2, TimeUnit.SECONDS))
                        assertTrue(manager.sendControlCommand(ControlCommandIdentifier.LISTENING_MODE.value,
                            byteArrayOf(2), expectedSocket = socket))
                    }
                } finally { swap.join(2_000) }
                assertFalse(swap.isAlive)
                assertNull(failure.get())
                val sent = fixture.shadow.output.bytes.toByteArray()
                assertEquals(0x4f, sent[11 + 4].toInt())
                device.disconnectControl()
                assertFalse(socket.isConnected)
            }
        }
    }

    @Test fun acceptedServiceRetiresBeforeTheExactAckAndPhysicalClose() = withTransport { fixture ->
        val manager = fixture.device.aacp
        val closes = AtomicInteger()
        fixture.shadow.onClose = { closes.incrementAndGet() }
        fixture.shadow.output.beforeWrite = {
            assertNull(manager.captureAudioSocket())
            assertNull(settingsSocket(manager))
            assertEquals(0L, fixture.device.state.value.controlSession)
            assertFalse(fixture.scope.isActive)
            assertFalse("Socket I/O must not hold the manager monitor", Thread.holdsLock(manager))
        }
        // The final word is opaque. It must not be echoed as the response status.
        manager.processPacket(request.copyOf().also { it[4] = 0xbe.toByte(); it[5] = 0xef.toByte() }, fixture.socket)
        assertArrayEquals(response, fixture.shadow.output.bytes.toByteArray())
        assertEquals(1, closes.get())
        assertFalse(fixture.socket.isConnected)
        assertEquals(ConnectionState.DISCONNECTED, fixture.device.connectionState.value)
        assertFalse(manager.sendAudioPacket(fixture.socket, byteArrayOf(4, 0, 4, 0, 1, 0)))
        manager.processPacket(request, fixture.socket)
        assertEquals(1, closes.get())
        assertArrayEquals(response, fixture.shadow.output.bytes.toByteArray())
    }

    @Test fun responseWriteFailureStillClosesAndRetiresTheAcceptedSession() = withTransport { fixture ->
        val closes = AtomicInteger()
        fixture.shadow.onClose = { closes.incrementAndGet() }
        fixture.shadow.output.failWrites = true
        fixture.device.aacp.processPacket(request, fixture.socket)
        assertEquals(1, closes.get())
        assertFalse(fixture.socket.isConnected)
        assertNull(fixture.device.aacp.captureAudioSocket())
        assertNull(settingsSocket(fixture.device.aacp))
        assertEquals(0L, fixture.device.state.value.controlSession)
        assertFalse(fixture.scope.isActive)
        assertEquals(0, fixture.shadow.output.bytes.size())
    }

    @Test fun closeBeforeCompletedInitializationDoesNotInventServiceAcceptance() = withTransport(accepted = false) { fixture ->
        // A peer connect response was received, but the host's initialization pass is not complete.
        assertNull(settingsSocket(fixture.device.aacp))
        fixture.device.aacp.processPacket(request, fixture.socket)
        assertNull(fixture.device.aacp.captureAudioSocket())
        assertEquals(0L, fixture.device.state.value.controlSession)
        assertFalse(fixture.socket.isConnected)
        assertEquals(0, fixture.shadow.output.bytes.size())
    }

    @Test fun explicitDisconnectCanClearDelegationOnlyOnTheAcceptedRetiredSocket() = withTransport { fixture ->
        val manager = fixture.device.aacp
        val closes = AtomicInteger()
        fixture.shadow.onClose = { closes.incrementAndGet() }
        fixture.shadow.output.beforeWrite = {
            assertNull(manager.captureAudioSocket())
            assertNull(settingsSocket(manager))
            assertEquals(0L, fixture.device.state.value.controlSession)
            assertFalse(fixture.scope.isActive)
            assertFalse(Thread.holdsLock(manager))
        }
        assertTrue(manager.disconnect(fixture.socket, clearStemDelegation = true))
        assertArrayEquals(byteArrayOf(4, 0, 4, 0, 9, 0, 0x39, 0, 0, 0, 0), fixture.shadow.output.bytes.toByteArray())
        assertEquals(1, closes.get())
        assertFalse(fixture.socket.isConnected)
        assertFalse(manager.sendAudioPacket(fixture.socket, byteArrayOf(4, 0, 4, 0, 1, 0)))
    }

    @Test fun explicitDisconnectDoesNotClearDelegationBeforeServiceAcceptance() = withTransport(accepted = false) { fixture ->
        val closes = AtomicInteger()
        fixture.shadow.onClose = { closes.incrementAndGet() }
        assertNull(settingsSocket(fixture.device.aacp))
        assertTrue(fixture.device.aacp.disconnect(fixture.socket, clearStemDelegation = true))
        assertEquals(0, fixture.shadow.output.bytes.size())
        assertEquals(1, closes.get())
        assertFalse(fixture.socket.isConnected)
        assertNull(fixture.device.aacp.captureAudioSocket())
        assertEquals(0L, fixture.device.state.value.controlSession)
    }

    @Test fun scrollingDisconnectClearsButtonSendBeforeTheMaskOnTheAcceptedTerminalSocket() = withTransport { fixture ->
        startScrolling(fixture)
        fixture.shadow.output.beforeWrite = {
            assertNull(fixture.device.aacp.captureAudioSocket())
            assertFalse(Thread.holdsLock(fixture.device.aacp))
        }
        assertTrue(fixture.device.aacp.disconnect(fixture.socket, clearStemDelegation = true))
        assertArrayEquals(byteArrayOf(4, 0, 4, 0, 9, 0, 5, 0, 0, 0, 0,
            4, 0, 4, 0, 9, 0, 0x39, 0, 0, 0, 0), fixture.shadow.output.bytes.toByteArray())
        assertFalse(fixture.socket.isConnected)
        assertFalse(fixture.device.stemGestureControlState.value.scrollingActive)
    }

    @Test fun aPeerCloseDuringScrollingSendsOnlyItsCloseResponse() = withTransport { fixture ->
        startScrolling(fixture)
        fixture.device.aacp.processPacket(request, fixture.socket)
        assertArrayEquals(response, fixture.shadow.output.bytes.toByteArray())
        assertFalse(fixture.socket.isConnected)
        assertFalse(fixture.device.stemGestureControlState.value.scrollingActive)
    }

    @Test fun failedScrollingTerminalClearStillRetiresAndClosesWithoutClaimingRestoration() = withTransport { fixture ->
        startScrolling(fixture)
        fixture.shadow.output.failWrites = true
        assertTrue(fixture.device.aacp.disconnect(fixture.socket, clearStemDelegation = true))
        assertEquals(0, fixture.shadow.output.bytes.size())
        assertFalse(fixture.socket.isConnected)
        assertFalse(fixture.device.stemGestureControlState.value.scrollingActive)
        assertNull(fixture.device.stemGestureControlState.value.requestedButtonSend)
        assertNull(fixture.device.stemGestureControlState.value.requestedMask)
    }

    private fun startScrolling(fixture: Fixture) {
        val device = fixture.device
        device.loadInitialState(device.state.value, AppleSettings(stemSwipeAction = StemSwipeAction.SCROLL_SCREEN),
            AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3))
        reportInitialMode(device.aacp, fixture.socket)
        assertTrue(device.updateStemGestureContext(true, false, null, fixture.socket, device.state.value.controlSession,
            foregroundAppPackage = "reader.app", scrollingAvailable = true))
        assertTrue(device.configureHoldActions(fixture.socket))
        assertTrue(device.stemGestureControlState.value.scrollingActive)
        fixture.shadow.output.bytes.reset()
    }

    @Test fun aCloseFromAStaleSocketCannotRetireOrAcknowledgeAReplacement() = withTransport { fixture ->
        val manager = fixture.device.aacp
        val replacement = socket()
        val replacementShadow = Shadow.extract<ProtocolReportSocketShadow>(replacement)
        val closes = AtomicInteger()
        replacementShadow.onClose = { closes.incrementAndGet() }
        try {
            bind(manager, replacement)
            (AACPManager::class.java.getDeclaredField("connectionEpoch").apply { isAccessible = true }
                .get(manager) as AtomicLong).set(1)
            reportInitialMode(manager, replacement)
            assertEquals(2L, fixture.device.state.value.controlSession)
            accept(manager, replacement, completed = true)
            val before = fixture.device.state.value
            manager.processPacket(request, fixture.socket)
            assertSame(before, fixture.device.state.value)
            assertSame(replacement, manager.captureAudioSocket())
            assertSame(replacement, settingsSocket(manager))
            assertTrue(replacement.isConnected)
            assertEquals(0, closes.get())
            assertEquals(0, fixture.shadow.output.bytes.size())
            assertEquals(0, replacementShadow.output.bytes.size())
        } finally { manager.disconnect(replacement); replacement.close() }
    }

    @Test fun logicalCloseCancelsPendingControlsAndTheirTimeoutJobs() = withTransport { fixture ->
        val manager = fixture.device.aacp
        val id = ControlCommandIdentifier.LISTENING_MODE
        assertTrue(manager.sendControlCommand(id.value, byteArrayOf(2), expectedSocket = fixture.socket))
        assertTrue(fixture.device.state.value.requestedControls.containsKey(id))
        val pending = timeouts(manager).values.toList()
        assertTrue(pending.isNotEmpty())
        assertTrue(pending.all { it.isActive })
        fixture.shadow.output.bytes.reset()
        manager.processPacket(request, fixture.socket)
        assertTrue(fixture.device.state.value.requestedControls.isEmpty())
        assertNull(fixture.device.state.value.lastListeningModeRequest)
        assertTrue(timeouts(manager).isEmpty())
        assertTrue(pending.all { !it.isActive })
        assertArrayEquals(response, fixture.shadow.output.bytes.toByteArray())
    }

    @Test fun closeAbortsABlockedGestureWriterBeforeWaitingForItsOwnerLock() = withTransport { fixture ->
        val manager = fixture.device.aacp
        val ownerLock = AppleDevice::class.java.getDeclaredField("stemGestureLock").apply { isAccessible = true }
            .get(fixture.device)
        val entered = CountDownLatch(1)
        val socketClosing = CountDownLatch(1)
        val closes = AtomicInteger()
        fixture.shadow.onClose = { closes.incrementAndGet(); socketClosing.countDown() }
        val writeResult = AtomicReference<Boolean?>()
        val workerFailure = AtomicReference<Throwable?>()
        val writer = thread {
            try {
                synchronized(ownerLock) {
                    writeResult.set(manager.sendAudioPacket(fixture.socket, byteArrayOf(4, 0, 4, 0, 9, 0)) {
                        entered.countDown()
                        check(socketClosing.await(2, TimeUnit.SECONDS)) { "Close did not abort the held write" }
                        throw IOException("Simulated socket closure aborts the write")
                    })
                }
            } catch (failure: Throwable) { workerFailure.set(failure) }
        }
        val closingFailure = AtomicReference<Throwable?>()
        val closer = thread(start = false) {
            try { manager.processPacket(request, fixture.socket) }
            catch (failure: Throwable) { closingFailure.set(failure) }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            closer.start()
            writer.join(2_000)
            closer.join(2_000)
            assertFalse(writer.isAlive)
            assertFalse(closer.isAlive)
            assertNull(workerFailure.get())
            assertNull(closingFailure.get())
            assertEquals(false, writeResult.get())
            assertEquals(1, closes.get())
            assertNull(manager.captureAudioSocket())
            assertFalse(fixture.socket.isConnected)
            val written = fixture.shadow.output.bytes.toByteArray()
            assertTrue(written.isEmpty() || written.contentEquals(response))
        } finally {
            socketClosing.countDown()
            writer.join(2_000)
            if (closer.state != Thread.State.NEW) closer.join(2_000)
        }
    }

    private class Fixture(val device: AppleDevice, val socket: BluetoothSocket, val scope: CoroutineScope) {
        val shadow: ProtocolReportSocketShadow get() = Shadow.extract(socket)
    }

    private fun withTransport(accepted: Boolean = true, test: (Fixture) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val device = AppleDevice(context, adapter, adapter.getRemoteDevice("00:11:22:33:44:55"), ConnectionState.CONNECTED)
        val socket = socket()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        bind(device.aacp, socket)
        AACPManager::class.java.getDeclaredField("connectionScope").apply { isAccessible = true }.set(device.aacp, scope)
        reportInitialMode(device.aacp, socket)
        assertEquals(1L, device.state.value.controlSession)
        accept(device.aacp, socket, accepted)
        try { test(Fixture(device, socket, scope)) }
        finally { device.aacp.disconnect(); socket.close(); scope.cancel() }
    }

    /** The fixture skips timed initialization; acceptance itself still enters through the real receive path. */
    private fun accept(manager: AACPManager, socket: BluetoothSocket, completed: Boolean) {
        manager.processPacket(byteArrayOf(1, 0, 4, 0, 0, 0, 1, 0, 3, 0) + ByteArray(8), socket)
        val startup = AACPManager::class.java.getDeclaredField("settingsStartup").apply { isAccessible = true }.get(manager)
        startup.javaClass.getDeclaredField("sent").apply { isAccessible = true }.setBoolean(startup, completed)
    }

    private fun socket(): BluetoothSocket = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }
    private fun reportInitialMode(manager: AACPManager, socket: BluetoothSocket) {
        // A genuine accepted control report establishes epoch + 1. Mode 2 remains a distinct pending write in its test.
        manager.processPacket(byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d, 1, 0, 0, 0), socket)
    }
    private fun bind(manager: AACPManager, socket: BluetoothSocket) {
        AACPManager::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(manager, socket)
    }
    private fun settingsSocket(manager: AACPManager): BluetoothSocket? = AACPManager::class.java.declaredMethods
        .single { it.name.startsWith("captureSettingsSocket") && it.parameterCount == 0 }.invoke(manager) as BluetoothSocket?

    @Suppress("UNCHECKED_CAST")
    private fun timeouts(manager: AACPManager): Map<ControlCommandIdentifier, Job> =
        AACPManager::class.java.getDeclaredField("controlTimeouts").apply { isAccessible = true }.get(manager)
            as Map<ControlCommandIdentifier, Job>
}
