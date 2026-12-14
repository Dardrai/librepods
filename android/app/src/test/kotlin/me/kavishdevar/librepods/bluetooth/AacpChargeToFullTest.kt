package me.kavishdevar.librepods.bluetooth

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ChargeToFullOutcome
import me.kavishdevar.librepods.core.devices.ChargeToFullResult
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.recentReadings
import me.kavishdevar.librepods.core.devices.ConnectionState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class, shadows = [ChargeToFullSocketShadow::class])
class AacpChargeToFullTest {
    private val id = ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE

    @Test fun requestSeparatesOriginalLevelsFromLaterReportsAndDoesNotTriggerMoreWrites() = withTransport { fixture ->
        val device = fixture.device
        device.aacp.processPacket(byteArrayOf(4, 0, 4, 0, 4, 0, 1, 2, 0, 63, 1, 0), fixture.socket)
        val component = BatteryComponent.RIGHT
        val result = device.aacp.requestChargeToFull(device.state.value.controlSession)
        assertEquals(mapOf(component to 63), result.startingLevels)
        assertTrue(result.recentReadings(device.state.value.battery, System.currentTimeMillis()).isEmpty())
        assertEquals(3, fixture.writer.frames.size)
        // The case usually advertises after the earbud socket closes. Use explicit scan
        // timestamps so this also exercises a delayed report containing the old level.
        device.aacp.disconnect(fixture.socket)
        val receipt = requireNotNull(device.aacp.chargeToFullRequest.value)
        val sent = requireNotNull(receipt.sentAtMillis)
        fun report(level: Int, at: Long) = device.receiveCaseBattery(
            setOf(Battery(component, level, BatteryStatus.CHARGING, at)), at)
        report(63, sent)
        assertTrue(receipt.recentReadings(device.state.value.battery, sent + 1_000).isEmpty())
        report(67, sent + 1_000)
        val reading = receipt.recentReadings(device.state.value.battery, sent + 1_000).single()
        assertEquals(63, reading.startingLevel)
        assertEquals(67, reading.battery.level)
        assertEquals(1, fixture.writer.frames.count { it[4].toInt() == 0x59 })
    }

    @Test fun supportedRequestWritesAllThreePacketsInOrderWithoutChangingSavedOrReportedPreference() = withTransport { fixture ->
        val device = fixture.device
        val originalPreference = device.state.value.controlStates[id]
        val originalSettings = device.settings.value
        val result = device.aacp.requestChargeToFull(device.state.value.controlSession)
        assertEquals(ChargeToFullOutcome.SENT, result.outcome)
        assertEquals(3, result.packetsWritten)
        val frames = fixture.writer.frames
        assertEquals(listOf(0x1b, 0x17, 0x59), frames.map { it[4].toInt() })
        assertEquals(listOf(41, 21, 25), frames.map { it.size })
        val clock = ByteBuffer.wrap(frames[0]).order(ByteOrder.LITTLE_ENDIAN)
        val start = clock.getInt(6).toLong() and 0xffff_ffffL
        assertEquals(start, OffsetDateTime.parse(frames[0].copyOfRange(16, 41).toString(Charsets.UTF_8)).toEpochSecond())
        assertArrayEquals(byteArrayOf(4, 0, 4, 0, 0x17, 0, 0, 0, 2, 0, 9, 0, 1) + ByteArray(8), frames[1])
        val window = ByteBuffer.wrap(frames[2]).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(start, window.getLong(9))
        assertEquals(start + 14_400, window.getLong(17))
        assertEquals(window.getLong(17), result.expiresAtSeconds)
        assertSame(originalPreference, device.state.value.controlStates[id])
        assertSame(originalSettings, device.settings.value)
        assertTrue(device.state.value.requestedControls.isEmpty())
        assertEquals(result, device.aacp.chargeToFullRequest.value)
        assertEquals(3, device.state.value.aacpPackets.size)
        frames.zip(device.state.value.aacpPackets.takeLast(3)).forEach { (frame, recorded) ->
            assertArrayEquals(frame, recorded.rawPacket)
        }
    }

    @Test fun acceptedHandshakeAndTheExactCapturedSessionAreRequiredBeforeAnyWrite() = withTransport(accepted = false) { fixture ->
        val manager = fixture.device.aacp
        val session = fixture.device.state.value.controlSession
        assertEquals(ChargeToFullOutcome.NOT_READY, manager.requestChargeToFull(session).outcome)
        accept(manager, fixture.socket, true)
        assertEquals(ChargeToFullOutcome.NOT_READY, manager.requestChargeToFull(session + 1).outcome)
        assertTrue(fixture.writer.frames.isEmpty())
        assertNull(manager.chargeToFullRequest.value)
    }

    @Test fun failuresAtEachWriteStopTheSequenceDoNotPublishSuccessAndPermitExplicitRetry() {
        for (failedIndex in 0..2) withTransport { fixture ->
            fixture.writer.failAt = failedIndex
            val manager = fixture.device.aacp
            val result = manager.requestChargeToFull(fixture.device.state.value.controlSession)
            assertEquals(ChargeToFullOutcome.WRITE_FAILED, result.outcome)
            assertEquals(failedIndex, result.packetsWritten)
            assertEquals(failedIndex, fixture.writer.frames.size)
            assertEquals(failedIndex, fixture.device.state.value.aacpPackets.size)
            assertNull(manager.chargeToFullRequest.value)
            fixture.writer.reset()
            assertEquals(ChargeToFullOutcome.SENT,
                manager.requestChargeToFull(fixture.device.state.value.controlSession).outcome)
            assertEquals(listOf(0x1b, 0x17, 0x59), fixture.writer.frames.map { it[4].toInt() })
        }
    }

    @Test fun aFreshDisabledReportBetweenWritesStopsBeforeTheRemainingPolicyCommands() = withTransport { fixture ->
        fixture.writer.beforeWrite = { index ->
            if (index == 0) reportLimit(fixture.device.aacp, fixture.socket, 2)
        }
        val result = fixture.device.aacp.requestChargeToFull(fixture.device.state.value.controlSession)
        assertEquals(ChargeToFullOutcome.WRITE_FAILED, result.outcome)
        assertEquals(listOf(0x1b), fixture.writer.frames.map { it[4].toInt() })
        assertArrayEquals(byteArrayOf(2), fixture.device.state.value.controlStates[id])
        assertNull(fixture.device.aacp.chargeToFullRequest.value)
    }

    @Test fun transportReplacementDuringAWriteCannotReceiveTheRestOfTheSequenceOrItsHistory() = withTransport { fixture ->
        val replacement = socket()
        try {
            fixture.writer.beforeWrite = { index ->
                if (index == 1) {
                    fixture.device.aacp.disconnect(fixture.socket)
                    prepare(fixture.device, replacement, true)
                }
            }
            val result = fixture.device.aacp.requestChargeToFull(fixture.device.state.value.controlSession)
            assertEquals(ChargeToFullOutcome.WRITE_FAILED, result.outcome)
            assertEquals(1, result.packetsWritten)
            assertTrue(Shadow.extract<ChargeToFullSocketShadow>(replacement).output.frames.isEmpty())
            assertTrue(fixture.device.state.value.aacpPackets.isEmpty())
            assertNull(fixture.device.aacp.chargeToFullRequest.value)
        } finally { fixture.device.aacp.disconnect(replacement); replacement.close() }
    }

    @Test fun pendingPreferenceAndStaleOrUnsupportedIdentityBlockAllWrites() = withTransport { fixture ->
        val original = fixture.device.state.value
        for (blocked in listOf(original.copy(liveFirmwareMetadata = null), original.copy(liveControlReports = emptySet()),
            original.copy(requestedControls = mapOf(id to byteArrayOf(1))),
            original.copy(liveFirmwareMetadata = original.liveFirmwareMetadata?.copy(version1 = "9C1", version3 = "9C1")))) {
            state(fixture.device).value = blocked
            assertNotEquals(ChargeToFullOutcome.SENT, fixture.device.aacp.requestChargeToFull(blocked.controlSession).outcome)
        }
        assertTrue(fixture.writer.frames.isEmpty())
    }

    @Test fun successfulRequestSurvivesReconnectWithoutAutoResendingAndOnlyBrieflyDebouncesExplicitRetries() = withTransport { fixture ->
        val manager = fixture.device.aacp
        val firstSession = fixture.device.state.value.controlSession
        val sent = manager.requestChargeToFull(firstSession)
        val duplicate = manager.requestChargeToFull(firstSession)
        assertEquals(ChargeToFullOutcome.ALREADY_REQUESTED, duplicate.outcome)
        assertEquals(sent.expiresAtSeconds, duplicate.expiresAtSeconds)
        assertEquals(3, fixture.writer.frames.size)
        manager.disconnect(fixture.socket)
        assertEquals(sent, manager.chargeToFullRequest.value)
        val replacement = socket()
        try {
            prepare(fixture.device, replacement, true)
            val output = Shadow.extract<ChargeToFullSocketShadow>(replacement).output
            assertTrue(output.frames.isEmpty())
            assertEquals(ChargeToFullOutcome.NOT_READY, manager.requestChargeToFull(firstSession).outcome)
            assertEquals(ChargeToFullOutcome.ALREADY_REQUESTED,
                manager.requestChargeToFull(fixture.device.state.value.controlSession).outcome)
            assertTrue(output.frames.isEmpty())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            assertEquals(ChargeToFullOutcome.SENT,
                manager.requestChargeToFull(fixture.device.state.value.controlSession).outcome)
            assertEquals(3, output.frames.size)
        } finally { manager.disconnect(replacement); replacement.close() }
    }

    @Test fun queuedAndWritingChargeLimitBlockFullChargeUntilThePreferenceIsConfirmed() = withTransport { fixture ->
        val manager = fixture.device.aacp
        val session = fixture.device.state.value.controlSession
        enableUiQueue(manager)
        val duringWrite = AtomicReference<ChargeToFullOutcome?>()
        val nextWrite = CountDownLatch(1)
        fixture.writer.beforeWrite = { index ->
            if (index == 0) duringWrite.set(manager.requestChargeToFull(session).outcome)
            if (index == 1) nextWrite.countDown()
        }
        synchronized(fixture.socket) {
            assertTrue(manager.queueUiControl(id, byteArrayOf(2)))
            assertEquals(ChargeToFullOutcome.NOT_READY, manager.requestChargeToFull(session).outcome)
            assertTrue(fixture.writer.frames.isEmpty())
            assertTrue(manager.queueUiControl(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG, byteArrayOf(1)))
        }
        assertTrue(nextWrite.await(2, TimeUnit.SECONDS))
        assertEquals(ChargeToFullOutcome.NOT_READY, duringWrite.get())
        assertEquals(ChargeToFullOutcome.NOT_READY, manager.requestChargeToFull(session).outcome)
        assertEquals(listOf(0x09, 0x09), fixture.writer.frames.map { it[4].toInt() })
        assertNull(manager.chargeToFullRequest.value)
        reportLimit(manager, fixture.socket, 2)
        assertEquals(ChargeToFullOutcome.CHARGE_LIMIT_NOT_ENABLED, manager.requestChargeToFull(session).outcome)
        reportLimit(manager, fixture.socket, 1)
        assertEquals(ChargeToFullOutcome.SENT, manager.requestChargeToFull(session).outcome)
    }

    @Test fun concurrentRequestsAreRejectedAndDisconnectCanAbortABlockedWrite() = withTransport { fixture ->
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val manager = fixture.device.aacp
        enableUiQueue(manager)
        val session = fixture.device.state.value.controlSession
        fixture.shadow.onClose = { closed.countDown() }
        fixture.writer.beforeWrite = {
            entered.countDown()
            check(closed.await(2, TimeUnit.SECONDS)) { "Retirement waited for the blocked writer" }
            throw IOException("Simulated close aborts the write")
        }
        val result = AtomicReference<ChargeToFullResult?>()
        val worker = thread { result.set(manager.requestChargeToFull(session)) }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(ChargeToFullOutcome.BUSY, manager.requestChargeToFull(session).outcome)
            assertFalse(manager.queueUiControl(id, byteArrayOf(2)))
            assertTrue(manager.disconnect(fixture.socket))
            worker.join(2_000)
            assertFalse(worker.isAlive)
            assertEquals(ChargeToFullOutcome.WRITE_FAILED, result.get()?.outcome)
            assertNull(manager.chargeToFullRequest.value)
            assertTrue(fixture.writer.frames.isEmpty())
            assertTrue(fixture.device.state.value.aacpPackets.isEmpty())
        } finally { closed.countDown(); worker.join(2_000) }
    }

    private class Fixture(val device: AppleDevice, val socket: BluetoothSocket) {
        val shadow: ChargeToFullSocketShadow get() = Shadow.extract(socket)
        val writer get() = shadow.output
    }

    private fun withTransport(accepted: Boolean = true, test: (Fixture) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val device = AppleDevice(context, adapter, adapter.getRemoteDevice("00:11:22:33:44:55"), ConnectionState.CONNECTED)
        val socket = socket()
        prepare(device, socket, accepted)
        try { test(Fixture(device, socket)) }
        finally { device.aacp.disconnect(); socket.close() }
    }

    private fun enableUiQueue(manager: AACPManager) {
        AACPManager::class.java.getDeclaredField("connectionScope").apply { isAccessible = true }
            .set(manager, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    private fun prepare(device: AppleDevice, socket: BluetoothSocket, accepted: Boolean) {
        val manager = device.aacp
        AACPManager::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(manager, socket)
        manager.processPacket(byteArrayOf(4, 0, 4, 0, 0x1d, 0, 0, 0, 0, 0, 0) +
            listOf("AirPods", "A3063", "Apple", "serial", "9B47", "9B47", "1.0", "update", "left", "right", "9B47")
                .joinToString("\u0000", postfix = "\u0000").toByteArray(), socket)
        reportLimit(manager, socket, 1)
        accept(manager, socket, accepted)
        Shadow.extract<ChargeToFullSocketShadow>(socket).output.reset()
        state(device).value = device.state.value.copy(aacpPackets = emptyList())
    }

    private fun reportLimit(manager: AACPManager, socket: BluetoothSocket, value: Byte) =
        manager.processPacket(byteArrayOf(4, 0, 4, 0, 9, 0, 0x3b, value, 0, 0, 0), socket)

    private fun accept(manager: AACPManager, socket: BluetoothSocket, completed: Boolean) {
        manager.processPacket(byteArrayOf(1, 0, 4, 0, 0, 0, 1, 0, 3, 0) + ByteArray(8), socket)
        val startup = AACPManager::class.java.getDeclaredField("settingsStartup").apply { isAccessible = true }.get(manager)
        startup.javaClass.getDeclaredField("sent").apply { isAccessible = true }.setBoolean(startup, completed)
    }

    private fun socket(): BluetoothSocket = Shadow.newInstanceOf(BluetoothSocket::class.java).also { it.connect() }
    @Suppress("UNCHECKED_CAST") private fun state(device: AppleDevice) = AppleDevice::class.java.getDeclaredField("_state")
        .apply { isAccessible = true }.get(device) as MutableStateFlow<AppleState>
}

@Implements(BluetoothSocket::class)
class ChargeToFullSocketShadow : ClosingBluetoothSocketShadow() {
    val output = ChargeToFullOutput()
    var onClose: (() -> Unit)? = null
    init { setOutputStream(output) }
    override fun onClosing() { onClose?.invoke() }
}

class ChargeToFullOutput : PipedOutputStream() {
    val frames = mutableListOf<ByteArray>()
    var failAt: Int? = null
    var beforeWrite: ((Int) -> Unit)? = null
    private var attempts = 0
    override fun write(data: ByteArray, offset: Int, length: Int) {
        val index = attempts++
        if (index == failAt) throw IOException("Test write failure")
        beforeWrite?.invoke(index)
        frames += data.copyOfRange(offset, offset + length)
    }
    override fun flush() = Unit
    fun reset() { frames.clear(); attempts = 0; failAt = null; beforeWrite = null }
}
