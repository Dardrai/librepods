package me.kavishdevar.librepods.bluetooth

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscovery
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscoveryMode
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ConnectedDevice
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.effectiveAllowOff
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothDevice
import java.io.IOException
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class,
    shadows = [RefreshSocketShadow::class, RefreshDeviceShadow::class])
class AacpSettingsRefreshTest {
    @Test fun aLegacyExplicitConnectRetainsItsGuardAfterApprovalBeforeAacpEpochCapture() {
        val device = createDevice()
        val replacement = socket()
        val created = AtomicInteger()
        val manager = AACPManager(device) { created.incrementAndGet(); replacement }
        AppleDevice::class.java.getDeclaredField("aacp").apply { isAccessible = true }.set(device, manager)
        val approved = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val held = AtomicBoolean(false)
        device.onExplicitConnect = {
            approved.countDown()
            check(resume.await(2, TimeUnit.SECONDS))
            ({ !held.get() })
        }
        val result = AtomicReference<Boolean?>()
        val worker = thread { result.set(device.connect()) }
        try {
            assertTrue(approved.await(2, TimeUnit.SECONDS))
            held.set(true)
            resume.countDown(); worker.join(2_000)
            assertEquals(false, result.get())
            assertEquals(0, created.get())
            assertNull(manager.captureAudioSocket())
        } finally { resume.countDown(); worker.join(2_000); manager.disconnect(); replacement.close() }
    }

    @Test fun sensorWatchdogSeesTheAdoptedTransportAtConstructionForEveryConnectPath() {
        @Suppress("UNCHECKED_CAST")
        val sensorType = Class.forName("me.kavishdevar.librepods.core.bluetooth.aacp.RTBuddyManager") as Class<Any>
        for (path in listOf("ordinary", "guarded", "refresh")) {
            val device = createDevice()
            val previous = socket(connected = true)
            val replacement = socket()
            val manager = AACPManager(device) { replacement }
            if (path == "refresh") bind(manager, previous)
            var checks = 0
            mockConstruction(sensorType) { _, context ->
                @Suppress("UNCHECKED_CAST")
                val isCurrent = context.arguments()[2] as () -> Boolean
                assertTrue("The $path sensor watchdog must see its transport during construction", isCurrent())
                assertSame(replacement, manager.captureAudioSocket())
                checks++
            }.use {
                try {
                    val connected = when (path) {
                        "ordinary" -> manager.connect()
                        "guarded" -> manager.connect({ true }) {}
                        else -> manager.refreshControlSession(requireNotNull(manager.prepareControlSessionRefresh())) { true }
                    }
                    assertTrue(path, connected)
                    assertEquals(path, 1, checks)
                } finally { manager.disconnect(); previous.close(); replacement.close() }
            }
        }
    }

    @Test fun cancellingAnExplicitPendingConnectClosesOnlyItsCapturedSocketAndAllowsANormalReplacement() {
        val device = createDevice()
        val nearbyBattery = setOf(Battery(BatteryComponent.CASE, 62, BatteryStatus.CHARGING, System.currentTimeMillis()))
        device.loadInitialState(AppleState(battery = nearbyBattery),
            AppleSettings(cacheDisconnectedComponentBattery = false), fixtureMetadata())
        val pending = socket()
        val replacement = socket()
        socketShadow(pending).blockConnect()
        val created = AtomicInteger()
        val manager = AACPManager(device) { if (created.getAndIncrement() == 0) pending else replacement }
        val captured = AtomicReference<BluetoothSocket?>()
        val result = AtomicReference<Boolean?>()
        val worker = thread { result.set(manager.connect({ true }, captured::set)) }
        try {
            assertTrue(socketShadow(pending).connectEntered.await(2, TimeUnit.SECONDS))
            assertSame(pending, captured.get())
            assertTrue(manager.cancelPendingConnect(pending))
            worker.join(2_000)
            assertFalse(worker.isAlive)
            assertEquals(false, result.get())
            assertNull(manager.captureAudioSocket())
            assertEquals("Cancelling pending AACP cannot erase the authenticated nearby reading", nearbyBattery,
                device.state.value.battery)
            assertTrue(manager.connect())
            assertSame(replacement, manager.captureAudioSocket())
            assertFalse(manager.cancelPendingConnect(pending))
            assertFalse(manager.cancelPendingConnect(replacement))
            assertEquals(0, socketShadow(replacement).closes.get())
            assertEquals(0, deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.disconnect(); pending.close(); replacement.close(); worker.join(2_000) }
    }

    @Test fun aPhysicallyConnectedSocketIsStillCancellableUntilItsControlSessionIsPublished() {
        val device = createDevice()
        val pending = socket()
        val manager = AACPManager(device) { pending }
        socketShadow(pending).afterConnectedCheck = {
            assertNull("The physical socket cannot expose audio before adoption", manager.captureAudioSocket())
            assertFalse(manager.ownsAudioSocket(pending))
            assertTrue(manager.cancelPendingConnect(pending))
        }
        try {
            assertFalse(manager.connect({ true }) { assertSame(pending, it) })
            assertNull(manager.captureAudioSocket())
            assertFalse(pending.isConnected)
            assertEquals(0, deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.disconnect(); pending.close() }
    }

    @Test fun lateCancellationCannotCloseAnAdoptedLiveConnection() {
        val device = createDevice()
        val live = socket()
        val manager = AACPManager(device) { live }
        val current = AtomicBoolean(true)
        var captured: BluetoothSocket? = null
        try {
            assertTrue(manager.connect(current::get) { captured = it })
            current.set(false)
            assertSame(live, captured)
            assertFalse(manager.cancelPendingConnect(live))
            assertSame(live, manager.captureAudioSocket())
            assertTrue(live.isConnected)
            assertEquals(0, socketShadow(live).closes.get())
        } finally { manager.disconnect(); live.close() }
    }

    @Test fun cancellationDuringSocketCreationClosesTheCreatedSocketBeforePublicationAndPreservesANewerTransport() {
        val device = createDevice()
        val created = socket()
        val replacement = socket(connected = true)
        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val current = AtomicBoolean(true)
        val captures = AtomicInteger()
        val manager = AACPManager(device) {
            factoryEntered.countDown()
            check(releaseFactory.await(2, TimeUnit.SECONDS))
            created
        }
        val result = AtomicReference<Boolean?>()
        val worker = thread { result.set(manager.connect(current::get) { captures.incrementAndGet() }) }
        try {
            assertTrue(factoryEntered.await(2, TimeUnit.SECONDS))
            current.set(false)
            bind(manager, replacement)
            releaseFactory.countDown()
            worker.join(2_000)
            assertFalse(worker.isAlive)
            assertEquals(false, result.get())
            assertEquals(0, captures.get())
            assertEquals(1, socketShadow(created).closes.get())
            assertEquals("Cancelled creation must never call socket.connect", 1L, socketShadow(created).connectEntered.count)
            assertSame(replacement, manager.captureAudioSocket())
            assertEquals(0, socketShadow(replacement).closes.get())
        } finally { releaseFactory.countDown(); manager.disconnect(); created.close(); replacement.close(); worker.join(2_000) }
    }

    @Test fun aRetiredGuardCannotCreateASocketAndLosingItAtThePendingCallbackCannotStartConnect() {
        val device = createDevice()
        val pending = socket()
        val created = AtomicInteger()
        val manager = AACPManager(device) { created.incrementAndGet(); pending }
        val current = AtomicBoolean(false)
        try {
            assertFalse(manager.connect(current::get) { fail("An old request cannot publish a socket") })
            assertEquals(0, created.get())
            current.set(true)
            assertFalse(manager.connect(current::get) { current.set(false) })
            assertEquals(1L, socketShadow(pending).connectEntered.count)
            assertNull(manager.captureAudioSocket())
            assertEquals(0, deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.disconnect(); pending.close() }
    }

    @Test fun aFailingPendingCallbackCleansUpItsSocket() {
        val device = createDevice()
        val pending = socket()
        val manager = AACPManager(device) { pending }
        try {
            assertFalse(manager.connect({ true }) { throw IOException("Retired callback") })
            assertNull(manager.captureAudioSocket())
            assertFalse(pending.isConnected)
            assertEquals(1, socketShadow(pending).closes.get())
        } finally { manager.disconnect(); pending.close() }
    }

    @Test fun ordinaryAndGuardedDeviceCallsReuseThePublishedTransportWithoutAnotherSocket() {
        val device = createDevice()
        val live = socket()
        val created = AtomicInteger()
        val manager = AACPManager(device) { created.incrementAndGet(); live }
        AppleDevice::class.java.getDeclaredField("aacp").apply { isAccessible = true }.set(device, manager)
        try {
            assertTrue(device.connect())
            assertTrue(device.connect({ true }) { fail("Existing live transport must not be captured as pending") })
            assertEquals(1, created.get())
            assertEquals(ConnectionState.CONNECTED, device.connectionState.value)
            assertSame(live, manager.captureAudioSocket())
            assertFalse(manager.cancelPendingConnect(live))
            assertEquals(0, deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.disconnect(); live.close() }
    }

    @Test fun reportsBlockedAcrossReconnectCannotPublishStateMetadataOrEvents() {
        fun packet(opcode: Int, vararg payload: Int) = byteArrayOf(4, 0, 4, 0, opcode.toByte(), 0) +
            payload.map { it.toByte() }.toByteArray()
        val information = packet(0x1d, 2, 0, 0, 4, 0) +
            listOf("Old name", "A3063", "Apple", "OLD", "9A348", "", "1", "updater", "LEFT", "RIGHT", "")
                .fold(byteArrayOf()) { bytes, field -> bytes + field.toByteArray() + byteArrayOf(0) }
        val accommodation = packet(0x53).copyOf(140).apply {
            this[6] = 0x84.toByte(); this[8] = 2; this[9] = 1; this[10] = 1; this[11] = 1
        }
        val routing = "040004001100ab8967452301620001e54a6c6f63616c73636f7265306446726561736f6e4848696a61636b763251617564696f526f7574696e6753636f7265312d015f617564696f526f7574696e675365744f776e657273686970546f46616c7365014b72656d6f746573636f7265a5".hexToByteArray()
        val reports = listOf(
            packet(8, 2, 0, 0, 0), packet(2, 1, 1, 1), packet(4, 1, 2, 1, 72, 2, 1),
            packet(0x23).copyOf(31).apply { this[6] = 3; this[18] = 1; this[19] = 'X'.code.toByte() },
            packet(9, 0x0d, 4, 0, 0, 0), packet(6, 0, 1), packet(0x4b, 2, 0, 1, 1),
            packet(0x19, 5, 1), packet(0x0e, 1, 2, 3, 4, 5, 6, 2),
            packet(0x2e, 0, 0, 1, 1, 2, 3, 4, 5, 6, 0, 0),
            routing,
            accommodation, information, packet(0x63, 5, 0, 1, 2, 80, 30, 65),
            packet(0x58, 1, 0).copyOf(22) + byteArrayOf(1, 0, 0, 0, 1, 0x55), packet(0x7e, 1)
        )
        for (report in reports) {
            val device = createDevice()
            if (report === routing) device.loadInitialState(AppleState(connectedDevices = listOf(
                ConnectedDevice(MacAddress("01:23:45:67:89:AB"), 0, 0, null))), AppleSettings(), fixtureMetadata())
            val manager = device.aacp
            val original = socket(connected = true)
            val replacement = socket(connected = true)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val emissions = AtomicInteger()
            scope.launch { device.events.collect { emissions.incrementAndGet() } }
            scope.launch { device.microphoneFrames.collect { emissions.incrementAndGet() } }
            bind(manager, original)
            AACPManager::class.java.getDeclaredField("connectionScope").apply { isAccessible = true }.set(manager, scope)
            if (report[4].toInt() == 0x0e || report === routing) {
                // This fixture binds a socket without running the usual session setup.
                // A live settings reply publishes the transport epoch before route reports.
                manager.processPacket(accommodation, original)
                assertTrue(device.state.value.controlSession > 0)
            }
            if (report === routing) {
                // A saved host list is not proof of a connection on this socket.
                assertTrue(device.state.value.connectedDevices.isEmpty())
                manager.processPacket(routing, original)
                assertEquals(0, emissions.get())
                manager.processPacket(packet(0x2e, 0, 0, 1, 1, 0x23, 0x45, 0x67, 0x89, 0xab, 0, 0), original)
                assertEquals(MacAddress("01:23:45:67:89:AB"), device.state.value.connectedDevices.single().macAddress)
            }
            val baseline = device.state.value
            val metadata = device.metadata.value
            val entered = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            var worker: Thread? = null
            try {
                synchronized(manager) {
                    val pending = thread {
                        try { entered.countDown(); manager.processPacket(report, original) }
                        catch (error: Throwable) { failure.set(error) }
                    }
                    worker = pending
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (pending.state != Thread.State.BLOCKED && pending.isAlive && System.nanoTime() < deadline) Thread.yield()
                    assertEquals(Thread.State.BLOCKED, pending.state)
                    bind(manager, replacement)
                }
                val completed = checkNotNull(worker)
                completed.join(2_000)
                assertFalse(completed.isAlive)
                assertNull(failure.get())
                val label = "opcode=${report[4]}"
                assertSame(label, baseline, device.state.value)
                assertSame(label, metadata, device.metadata.value)
                assertEquals(label, 0, emissions.get())
                manager.processPacket(report, null)
                assertSame(label, baseline, device.state.value)
                assertSame(label, metadata, device.metadata.value)
                assertEquals(label, 0, emissions.get())
                manager.processPacket(report, replacement)
                assertTrue("The current transport must still publish $label", device.state.value !== baseline ||
                    device.metadata.value !== metadata || emissions.get() > 0)
            } finally {
                manager.disconnect(); scope.cancel(); original.close(); replacement.close(); worker?.join(2_000)
            }
        }
    }

    @Test fun retiringTheTransportCancelsAnEventWaitingForItsSubscriber() {
        val device = createDevice()
        val manager = device.aacp
        val original = socket(connected = true)
        val replacement = socket(connected = true)
        val transportScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val subscriberScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val resume = CompletableDeferred<Unit>()
        val emissions = AtomicInteger()
        subscriberScope.launch { device.events.collect { if (emissions.incrementAndGet() == 1) resume.await() } }
        bind(manager, original)
        AACPManager::class.java.getDeclaredField("connectionScope").apply { isAccessible = true }.set(manager, transportScope)
        val report = byteArrayOf(4, 0, 4, 0, 0x19, 0, 5, 1)
        try {
            manager.processPacket(report, original)
            manager.processPacket(report, original)
            assertEquals(1, emissions.get())
            assertTrue(manager.disconnect(original))
            bind(manager, replacement)
            resume.complete(Unit)
            assertEquals("A suspended old event must not reach the replacement session", 1, emissions.get())
        } finally { manager.disconnect(); transportScope.cancel(); subscriberScope.cancel(); original.close(); replacement.close() }
    }

    @Test fun replacementBeforeTheOldReaderRetiresStartsANewWearSession() {
        val device = createDevice()
        val original = socket(connected = true)
        val replacement = socket()
        val manager = AACPManager(device) { replacement }
        val mode = byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d, 2, 0, 0, 0)
        val worn = byteArrayOf(4, 0, 4, 0, 6, 0, 0, 0)
        try {
            bind(manager, original)
            manager.processPacket(mode, original)
            manager.processPacket(worn, original)
            val first = device.state.value
            assertTrue(first.liveWearReport)
            original.close() // The old reader has not called disconnect(original) yet.
            assertTrue(manager.connect())
            val nextSession = device.state.value.controlSession
            assertTrue(nextSession > first.controlSession)
            assertFalse(manager.disconnect(original, notifyDevice = true))
            manager.processPacket(mode, replacement)
            assertEquals(nextSession, device.state.value.controlSession)
            assertFalse(device.state.value.liveWearReport)
            manager.processPacket(worn, replacement)
            assertTrue(device.state.value.liveWearReport)
        } finally { manager.disconnect(); original.close(); replacement.close() }
    }

    @Test fun aConnectResultCannotRestoreConnectedAfterItsSocketWasRetired() {
        val device = createDevice()
        val manager = device.aacp
        val original = socket(connected = true)
        bind(manager, original)
        try {
            assertTrue(device.connect())
            assertEquals(ConnectionState.CONNECTED, device.connectionState.value)
            socketShadow(original).afterConnectedCheck = { assertTrue(manager.disconnect(original, notifyDevice = true)) }
            assertFalse(device.connect())
            assertNull(manager.captureAudioSocket())
            assertEquals(ConnectionState.DISCONNECTED, device.connectionState.value)
        } finally { manager.disconnect(); original.close() }
    }

    @Test fun anOlderFailedConnectCannotOverwriteTheReplacementConnectionsStateOrReportSuccess() {
        val device = createDevice()
        val manager = device.aacp
        val original = socket(connected = true)
        val replacement = socket(connected = true)
        val lock = AACPManager::class.java.getDeclaredField("connectLock").apply { isAccessible = true }
            .get(manager) as java.util.concurrent.locks.ReentrantLock
        val result = AtomicReference<Boolean?>()
        var worker: Thread? = null
        bind(manager, original)
        try {
            lock.lock()
            try {
                val pending = thread { result.set(device.connect()) }
                worker = pending
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (!lock.hasQueuedThread(pending) && pending.isAlive && System.nanoTime() < deadline) Thread.yield()
                assertTrue(lock.hasQueuedThread(pending))
                assertTrue(manager.disconnect(original, notifyDevice = true))
                bind(manager, replacement)
                assertTrue(device.connect())
            } finally { lock.unlock() }
            val completed = checkNotNull(worker)
            completed.join(2_000)
            assertFalse(completed.isAlive)
            assertEquals(false, result.get())
            assertSame(replacement, manager.captureAudioSocket())
            assertEquals(ConnectionState.CONNECTED, device.connectionState.value)
        } finally { manager.disconnect(); original.close(); replacement.close(); worker?.join(2_000) }
    }

    @Test fun retiredTransportCannotPublishKeysAfterItsInitialOwnershipCheck() {
        val device = createDevice()
        val manager = device.aacp
        val original = socket(connected = true)
        val replacement = socket(connected = true)
        fun keys(value: Int): ByteArray {
            fun record(type: Int) = byteArrayOf(type.toByte(), 0, 16, 0) + ByteArray(16) { value.toByte() }
            return byteArrayOf(4, 0, 4, 0, 0x31, 0, 2) + record(1) + record(4)
        }
        bind(manager, original)
        manager.processPacket(keys(1), original)
        assertArrayEquals(ByteArray(16) { 1 }, device.state.value.magicKeys[MagicKeyType.IRK])
        val entered = CountDownLatch(1)
        var worker: Thread? = null
        try {
            synchronized(manager) {
                val pending = thread {
                    entered.countDown()
                    manager.processPacket(keys(2), original)
                }
                worker = pending
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (pending.state != Thread.State.BLOCKED && pending.isAlive && System.nanoTime() < deadline) Thread.yield()
                assertEquals("The old report must wait at the transport lifecycle monitor", Thread.State.BLOCKED, pending.state)
                bind(manager, replacement)
                manager.processPacket(keys(3), replacement)
            }
            val completed = checkNotNull(worker)
            completed.join(2_000)
            assertFalse(completed.isAlive)
            assertArrayEquals(ByteArray(16) { 3 }, device.state.value.magicKeys[MagicKeyType.IRK])
            assertArrayEquals(ByteArray(16) { 3 }, device.state.value.magicKeys[MagicKeyType.ENC_KEY])
            manager.processPacket(keys(4), null)
            assertArrayEquals("A report without a live transport cannot replace pairing keys",
                ByteArray(16) { 3 }, device.state.value.magicKeys[MagicKeyType.IRK])
        } finally { manager.disconnect(); original.close(); replacement.close(); worker?.join(2_000) }
    }

    private val handshake = "00000400010003000000000000000000"
    private val stemInformation = byteArrayOf(4, 0, 4, 0, 0x1d, 0, 0, 0, 0, 0, 0) +
        listOf("AirPods", "A3064", "Apple", "serial", "9B47", "9B47", "1.0", "update", "left", "right", "9B47")
            .joinToString("\u0000", postfix = "\u0000").toByteArray()

    private fun accept(socket: BluetoothSocket) {
        val accepted = byteArrayOf(1, 0, 4, 0, 0, 0, 1, 0, 3, 0) + ByteArray(8)
        socketShadow(socket).inputStreamFeeder.apply { write(accepted); flush() }
    }

    private fun awaitFastConnect(manager: AACPManager, session: Long) = runBlocking {
        withTimeout(5_000) {
            var ready = manager.prepareStemDiscoveryRefresh(session, StemDiscoveryMode.FAST_CONNECT)
            while (ready == null) {
                delay(20)
                ready = manager.prepareStemDiscoveryRefresh(session, StemDiscoveryMode.FAST_CONNECT)
            }
            requireNotNull(ready)
        }
    }

    @Test fun retiredStemRouteCanOnlyReopenControlAndIgnoresLateEventsFromTheOriginal() {
        val device = createDevice(initialState = ConnectionState.CONNECTING)
        val original = socket()
        val replacement = socket()
        val sockets = listOf(original, replacement)
        val created = AtomicInteger()
        val manager = AACPManager(device) { sockets[created.getAndIncrement()] }
        AppleDevice::class.java.getDeclaredField("aacp").apply { isAccessible = true }.set(device, manager)
        val frames = CopyOnWriteArrayList<String>()
        val replacementStarted = CountDownLatch(1)
        for (socket in sockets) {
            socketShadow(socket).output.onFrame = { frame ->
                frames += frame
                if (frame == handshake) {
                    accept(socket)
                    if (socket === replacement) replacementStarted.countDown()
                }
            }
        }
        fun reading() = runBlocking { withTimeout(1_000) { manager.observeStemTelemetry().first() } }
        val switching = byteArrayOf(4, 0, 4, 0, 0x47, 0)
        try {
            assertTrue(manager.connect())
            val session = device.state.value.controlSession
            manager.processPacket(stemInformation, original)
            val oldRequest = awaitFastConnect(manager, session)
            manager.processPacket(switching, original)
            assertEquals(StemDiscovery.RETIRED, reading().discovery)
            assertNull(manager.prepareStemDiscoveryRefresh(session, StemDiscoveryMode.FAST_CONNECT))
            assertFalse(manager.refreshControlSession(oldRequest) { true })
            assertSame(original, manager.captureAudioSocket())
            val reopen = requireNotNull(manager.prepareStemDiscoveryRefresh(session, StemDiscoveryMode.REOPEN))
            assertTrue(manager.refreshControlSession(reopen) { true })
            assertTrue(replacementStarted.await(3, TimeUnit.SECONDS))
            val current = device.state.value.controlSession
            assertNotEquals(session, current)
            manager.processPacket(stemInformation, replacement)
            awaitFastConnect(manager, current)

            manager.processPacket(switching, original)
            assertNotEquals(StemDiscovery.RETIRED, reading().discovery)
            assertNotNull(manager.prepareStemDiscoveryRefresh(current, StemDiscoveryMode.FAST_CONNECT))
            assertNull(manager.prepareStemDiscoveryRefresh(session, StemDiscoveryMode.REOPEN))

            // Confirmed role changes can refresh the catalog without another control connection.
            manager.processPacket(byteArrayOf(4, 0, 4, 0, 8, 0, 1, 0, 0, 0), replacement)
            val before = reading()
            val stale = requireNotNull(manager.prepareStemDiscoveryRefresh(current, StemDiscoveryMode.FAST_CONNECT))
            manager.processPacket(byteArrayOf(4, 0, 4, 0, 8, 0, 2, 0, 0, 0), replacement)
            assertFalse(manager.refreshControlSession(stale) { true })
            val after = reading()
            assertTrue(after.primaryGeneration > before.primaryGeneration)
            assertNotEquals(StemDiscovery.RETIRED, after.discovery)
            assertEquals(current, device.state.value.controlSession)
            assertSame(replacement, manager.captureAudioSocket())
            assertEquals(2, created.get())
            assertEquals(1, socketShadow(original).closes.get())
            assertEquals(0, socketShadow(replacement).closes.get())
            assertFalse(frames.contains("040004004500"))
            assertEquals(0, deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.disconnect(); sockets.forEach { it.close() } }
    }

    @Test fun armedClassicReconnectPrimesBeforeAnySettingsAndNeverRepeats() {
        val device = createDevice(initialState = ConnectionState.CONNECTING)
        val original = socket()
        val prime = socket()
        val replacement = socket()
        val ordinary = socket()
        val sockets = listOf(original, prime, replacement, ordinary)
        val created = AtomicInteger()
        val manager = AACPManager(device) { sockets[created.getAndIncrement()] }
        AppleDevice::class.java.getDeclaredField("aacp").apply { isAccessible = true }.set(device, manager)
        val first = LinkedBlockingQueue<String>()
        val frames = CopyOnWriteArrayList<String>()
        val after = LinkedBlockingQueue<String>()
        socketShadow(original).output.onFrame = { first += it }
        socketShadow(prime).output.onFrame = {
            frames += it
            if (it == handshake) accept(prime)
        }
        socketShadow(replacement).output.onFrame = { after += it }
        try {
            assertTrue(manager.connect())
            assertEquals(handshake, first.poll(3, TimeUnit.SECONDS))
            val session = device.state.value.controlSession
            assertFalse(manager.armStemLinkCheck(session, 0))
            manager.processPacket(stemInformation, original)
            accept(original)
            awaitFastConnect(manager, session)
            assertFalse(manager.armStemLinkCheck(session + 1, 0))
            assertFalse(manager.armStemLinkCheck(session, 1))
            assertTrue(manager.armStemLinkCheck(session, 0))
            manager.observeStemLinkLoss(classic = true)
            manager.disconnect()
            assertTrue(manager.connect())
            assertEquals(listOf(handshake, "040004004500"), frames)
            assertEquals(1, socketShadow(prime).closes.get())
            assertSame(replacement, manager.captureAudioSocket())
            assertEquals(handshake, after.poll(3, TimeUnit.SECONDS))
            accept(replacement)
            assertEquals(listOf("040004004d00d700000000000000", "040004000f00ffffffff",
                "04000400010008", "04000400170000001000040008012200"),
                List(4) { after.poll(2, TimeUnit.SECONDS) })
            assertEquals(0L, manager.stemLinkDeadline.value)
            manager.observeStemLinkLoss(classic = true)
            manager.disconnect()
            assertTrue(manager.connect())
            assertSame(ordinary, manager.captureAudioSocket())
            assertEquals(4, created.get())
        } finally { manager.disconnect(); sockets.forEach { it.close() } }
    }

    private fun connectIdleStemControls(device: AppleDevice, manager: AACPManager, socket: BluetoothSocket,
        frames: LinkedBlockingQueue<String>): Long {
        socketShadow(socket).output.onFrame = { frames += it }
        assertTrue(manager.connect())
        assertSame(socket, manager.captureAudioSocket())
        assertEquals(handshake, frames.poll(3, TimeUnit.SECONDS))
        val session = device.state.value.controlSession
        manager.processPacket(stemInformation, socket)
        accept(socket)
        awaitFastConnect(manager, session)
        return session
    }

    @Test fun automaticStemDiscoveryOnlyPrimesOnceOnAnEnabledPairsNewClassicLink() {
        val device = createDevice(initialState = ConnectionState.CONNECTING)
        val sockets = List(6) { socket() }
        val frames = List(sockets.size) { LinkedBlockingQueue<String>() }
        val created = AtomicInteger()
        val manager = AACPManager(device) { sockets[created.getAndIncrement()] }
        AppleDevice::class.java.getDeclaredField("aacp").apply { isAccessible = true }.set(device, manager)
        val fastConnect = "040004004500"
        fun attach(index: Int) = connectIdleStemControls(device, manager, sockets[index], frames[index])
        try {
            val session = attach(0)
            assertFalse(device.settings.value.automaticStemDiscovery)
            assertFalse(manager.setAutomaticStemDiscovery(session + 1, 0, true))
            assertFalse(manager.setAutomaticStemDiscovery(session, 1, true))
            assertFalse(device.settings.value.automaticStemDiscovery)
            assertTrue(manager.setAutomaticStemDiscovery(session, 0, true))
            assertTrue(device.settings.value.automaticStemDiscovery)
            assertEquals(1, created.get())
            assertFalse(frames[0].contains(fastConnect))

            manager.observeStemLinkLoss(classic = false)
            manager.disconnect()
            attach(1)
            assertTrue(device.settings.value.automaticStemDiscovery)
            assertEquals(2, created.get())

            val prime = sockets[2]
            socketShadow(prime).output.onFrame = {
                frames[2] += it
                if (it == handshake) accept(prime)
            }
            manager.observeStemLinkLoss(classic = true)
            manager.disconnect()
            attach(3)
            assertEquals(listOf(handshake, fastConnect), frames[2].toList())
            assertEquals(1, socketShadow(prime).closes.get())
            assertEquals(listOf("040004004d00d700000000000000", "040004000f00ffffffff",
                "04000400010008", "04000400170000001000040008012200"),
                List(4) { frames[3].poll(2, TimeUnit.SECONDS) })
            assertTrue(device.settings.value.automaticStemDiscovery)

            manager.disconnect() // Only AACP was lost. This must not spend another Fast Connect.
            val reopened = attach(4)
            assertEquals(5, created.get())
            assertTrue(device.settings.value.automaticStemDiscovery)
            assertTrue(manager.setAutomaticStemDiscovery(reopened, 0, false))
            manager.observeStemLinkLoss(classic = true)
            manager.disconnect()
            attach(5)
            assertFalse(device.settings.value.automaticStemDiscovery)
            assertEquals(6, created.get())
            assertEquals(1, frames.sumOf { queue -> queue.count { it == fastConnect } })
            assertEquals(0, deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.disconnect(); sockets.forEach { it.close() } }
    }

    @Test fun automaticStemPrivateFactoryFailureFallsBackToOrdinaryControlsWithoutRetry() {
        val device = createDevice(initialState = ConnectionState.CONNECTING)
        val original = socket()
        val fallback = socket()
        val created = AtomicInteger()
        val manager = AACPManager(device) {
            when (created.getAndIncrement()) {
                0 -> original
                1 -> throw NoSuchMethodException("Private socket unavailable")
                else -> fallback
            }
        }
        AppleDevice::class.java.getDeclaredField("aacp").apply { isAccessible = true }.set(device, manager)
        try {
            val session = connectIdleStemControls(device, manager, original, LinkedBlockingQueue())
            assertTrue(manager.setAutomaticStemDiscovery(session, 0, true))
            manager.observeStemLinkLoss(classic = true)
            manager.disconnect()
            val frames = LinkedBlockingQueue<String>()
            connectIdleStemControls(device, manager, fallback, frames)
            assertEquals(3, created.get())
            assertFalse(frames.contains("040004004500"))
            assertTrue(device.settings.value.automaticStemDiscovery)
        } finally { manager.disconnect(); original.close(); fallback.close() }
    }

    @Test fun fastConnectPrimesOnlyThePrivateSocketThenDiscoversOnTheAcceptedReplacement() {
        val device = createDevice(initialState = ConnectionState.CONNECTING)
        val original = socket()
        val prime = socket()
        val replacement = socket()
        val sockets = listOf(original, prime, replacement)
        val created = AtomicInteger()
        val manager = AACPManager(device) { sockets[created.getAndIncrement()] }
        AppleDevice::class.java.getDeclaredField("aacp").apply { isAccessible = true }.set(device, manager)

        val originalStarted = CountDownLatch(1)
        val privateFrames = CopyOnWriteArrayList<String>()
        val replacementFrames = LinkedBlockingQueue<String>()
        val countryRequested = CountDownLatch(1)
        val privatePublished = AtomicBoolean()
        socketShadow(original).output.onFrame = { if (it == handshake) originalStarted.countDown() }
        socketShadow(prime).output.onFrame = { frame ->
            if (manager.captureAudioSocket() === prime) privatePublished.set(true)
            privateFrames += frame
            if (frame == handshake) accept(prime)
        }
        socketShadow(replacement).output.onFrame = { frame ->
            replacementFrames += frame
            if (frame.startsWith("040004002900")) countryRequested.countDown()
        }
        try {
            assertTrue(manager.connect())
            assertTrue(originalStarted.await(3, TimeUnit.SECONDS))
            val session = device.state.value.controlSession
            val mode = StemDiscoveryMode.FAST_CONNECT
            manager.processPacket(stemInformation, original)
            assertEquals("9B47", device.state.value.liveFirmwareMetadata?.publicFirmware)
            assertNull("Live metadata alone cannot authorize a refresh", manager.prepareStemDiscoveryRefresh(session, mode))
            accept(original)
            val request = awaitFastConnect(manager, session)
            assertNull(manager.prepareStemDiscoveryRefresh(session + 1, mode))
            runBlocking {
                val refresh = async(Dispatchers.IO) { manager.refreshControlSession(request) { true } }
                assertEquals(handshake, replacementFrames.poll(8, TimeUnit.SECONDS))
                manager.processPacket(byteArrayOf(4, 0, 4, 0, 2, 0, 1, 1, 1), replacement)
                assertEquals(1, device.state.value.capabilities.size)
                assertNull("Unsolicited capabilities cannot accept service 4",
                    replacementFrames.poll(400, TimeUnit.MILLISECONDS))
                accept(replacement)
                assertTrue(refresh.await())
            }
            assertFalse(privatePublished.get())
            assertEquals(listOf(handshake, "040004004500"), privateFrames)
            assertEquals(1, socketShadow(original).closes.get())
            assertEquals(1, socketShadow(prime).closes.get())
            assertSame(replacement, manager.captureAudioSocket())
            assertEquals(listOf("040004004d00d700000000000000", "040004000f00ffffffff",
                "04000400010008", "04000400170000001000040008012200"), List(4) { replacementFrames.poll() })
            assertNotEquals(session, device.state.value.controlSession)
            manager.processPacket(stemInformation, replacement)
            assertNotNull(manager.prepareStemDiscoveryRefresh(device.state.value.controlSession, mode))
            assertNull(manager.prepareStemDiscoveryRefresh(session, mode))
            assertNull("Wait for WX before sending the clock or remaining settings",
                replacementFrames.poll(1_800, TimeUnit.MILLISECONDS))
            // WX log type 3, activity service, empty serialized dictionary. No stem pair required.
            manager.processPacket("040004001700000010001200080110032a0c080e1208d300000000000081".hexToByteArray(), replacement)
            assertTrue("Ordinary setup resumes after WX", countryRequested.await(3, TimeUnit.SECONDS))
            assertFalse(replacementFrames.contains("040004004500"))
            assertFalse(manager.refreshControlSession(request) { true })
            assertSame(replacement, manager.captureAudioSocket())
            assertEquals(3, created.get())
            assertEquals(0, deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.disconnect(); sockets.forEach { it.close() } }
    }

    @Test fun refreshReopensOnlyControlTransportAndPreservesConfirmedSettingsAndKeys() {
        val device = createDevice()
        val id = ControlCommandIdentifier.LISTENING_MODE
        val controls = mapOf(id to byteArrayOf(4))
        val keys = mapOf(MagicKeyType.IRK to ByteArray(16) { 1 }, MagicKeyType.ENC_KEY to ByteArray(16) { 2 })
        val liveBatteries = setOf(Battery(BatteryComponent.CASE, 62, BatteryStatus.CHARGING, System.currentTimeMillis() - 1000))
        device.loadInitialState(AppleState(controlStates = controls, magicKeys = keys, battery = liveBatteries,
            requestedControls = mapOf(id to byteArrayOf(2))), AppleSettings(allowOffChoice = true), fixtureMetadata())
        val confirmedControls = device.state.value.controlStates
        val original = socket()
        val replacement = socket()
        val created = AtomicInteger()
        val manager = AACPManager(device, socketFactory = { if (created.getAndIncrement() == 0) original else replacement })
        try {
            assertTrue(manager.connect())
            assertTrue(manager.setHeadTrackingEnabled(true, Any()))
            val request = requireNotNull(manager.prepareControlSessionRefresh())
            assertTrue(manager.refreshControlSession(request) { true })
            assertFalse(original.isConnected)
            assertSame(replacement, manager.captureAudioSocket())
            assertSame(confirmedControls, device.state.value.controlStates)
            assertSame(keys, device.state.value.magicKeys)
            assertEquals("Reopening only AACP must retain the unchanged physical battery observation", liveBatteries, device.state.value.battery)
            assertTrue(device.state.value.requestedControls.isEmpty())
            assertEquals("The replacement sensor session must retain the user's active intent", BuddyState.WAITING,
                device.state.value.headTrackingState)
            assertEquals(true, device.settings.value.allowOffChoice)
            assertEquals(ConnectionState.CONNECTED, device.connectionState.value)
            assertEquals("A settings refresh must not disconnect native audio profiles", 0,
                deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.disconnect(); original.close(); replacement.close() }
    }

    @Test fun releasingMotionDuringTheControlRefreshGapCannotReplayItOnTheReplacement() {
        for (keepOtherOwner in listOf(false, true)) {
            val device = createDevice()
            val original = socket()
            val replacement = socket()
            val reconnected = socket()
            val replacementShadow = socketShadow(replacement)
            replacementShadow.blockConnect()
            val created = AtomicInteger()
            val manager = AACPManager(device) {
                when (created.getAndIncrement()) { 0 -> original; 1 -> replacement; else -> reconnected }
            }
            val released = Any()
            val live = Any()
            assertTrue(manager.connect())
            assertTrue(manager.setHeadTrackingEnabled(true, released))
            if (keepOtherOwner) assertTrue(manager.setHeadTrackingEnabled(true, live))
            val request = requireNotNull(manager.prepareControlSessionRefresh())
            val result = AtomicReference<Boolean?>()
            val worker = thread { result.set(manager.refreshControlSession(request) { true }) }
            try {
                assertTrue(replacementShadow.connectEntered.await(2, TimeUnit.SECONDS))
                assertNull(manager.captureAudioSocket())
                assertTrue(manager.setHeadTrackingEnabled(false, released))
                replacementShadow.unblockConnect()
                worker.join(2_000)
                assertFalse(worker.isAlive)
                assertEquals(true, result.get())
                assertEquals(if (keepOtherOwner) BuddyState.WAITING else BuddyState.INACTIVE,
                    device.state.value.headTrackingState)
                manager.setHeadTrackingEnabled(false, live)
                assertEquals(BuddyState.INACTIVE, device.state.value.headTrackingState)
                assertTrue(manager.setHeadTrackingEnabled(true, Any()))
                manager.disconnect()
                assertTrue(manager.connect())
                assertEquals("A normal reconnection must not replay motion owners", BuddyState.INACTIVE,
                    device.state.value.headTrackingState)
            } finally {
                replacementShadow.unblockConnect()
                manager.disconnect(); original.close(); replacement.close(); reconnected.close(); worker.join(2_000)
            }
        }
    }

    @Test fun bothBudsInCaseRetireMotionUntilAnExplicitRequestAfterTheyLeave() {
        val device = createDevice()
        val socket = socket()
        val manager = AACPManager(device) { socket }
        fun ears(left: Int, right: Int) = manager.processPacket(
            byteArrayOf(4, 0, 4, 0, 6, 0, left.toByte(), right.toByte()), socket)
        try {
            assertTrue(manager.connect())
            assertEquals("A control connection alone cannot request motion", BuddyState.INACTIVE, device.state.value.headTrackingState)
            assertTrue(manager.setHeadTrackingEnabled(true, Any()))
            assertTrue(manager.setHeadTrackingEnabled(true, Any()))
            ears(2, 0)
            assertEquals("One bud in the case does not retire the other owner's stream", BuddyState.WAITING,
                device.state.value.headTrackingState)
            ears(2, 2)
            assertEquals(BuddyState.INACTIVE, device.state.value.headTrackingState)
            assertFalse(manager.setHeadTrackingEnabled(true, Any()))
            ears(0, 0)
            manager.setSensorsSuspended(true)
            manager.setSensorsSuspended(false)
            assertEquals(BuddyState.INACTIVE, device.state.value.headTrackingState)
            assertTrue(manager.setHeadTrackingEnabled(true, Any()))
            assertEquals(BuddyState.WAITING, device.state.value.headTrackingState)
        } finally { manager.disconnect(); socket.close() }
    }

    @Test fun cancellingBlockedConnectClosesItsReplacementAndCannotPublishSuccess() {
        val device = createDevice()
        val observedAt = System.currentTimeMillis() - 1000
        device.loadInitialState(AppleState(battery = setOf(Battery(BatteryComponent.CASE, 62, BatteryStatus.CHARGING, observedAt))),
            AppleSettings(), fixtureMetadata())
        val original = socket(connected = true)
        val replacement = socket()
        socketShadow(replacement).blockConnect()
        val manager = AACPManager(device, socketFactory = { replacement })
        bind(manager, original)
        val request = requireNotNull(manager.prepareControlSessionRefresh())
        val result = AtomicReference<Boolean?>()
        val worker = thread { result.set(manager.refreshControlSession(request) { true }) }
        try {
            assertTrue(socketShadow(replacement).connectEntered.await(2, TimeUnit.SECONDS))
            manager.cancelControlSessionRefresh(request)
            worker.join(2_000)
            assertFalse("Closing the owned transport must release blocked connect", worker.isAlive)
            assertEquals(false, result.get())
            assertFalse(replacement.isConnected)
            assertNull(manager.captureAudioSocket())
            assertEquals(Battery(BatteryComponent.CASE, 62, BatteryStatus.DISCONNECTED, observedAt, present = false),
                device.state.value.battery.single())
            assertEquals(0, deviceShadow(device.bluetoothDevice).disconnects.get())
        } finally { manager.cancelControlSessionRefresh(request); replacement.close(); original.close(); worker.join(2_000) }
    }

    @Test fun cancellingAnOldRefreshCannotCloseANewerSuccessfulRefresh() {
        val device = createDevice()
        val original = socket(connected = true)
        val first = socket()
        val second = socket()
        val created = AtomicInteger()
        val manager = AACPManager(device, socketFactory = { if (created.getAndIncrement() == 0) first else second })
        bind(manager, original)
        try {
            val oldRequest = requireNotNull(manager.prepareControlSessionRefresh())
            assertTrue(manager.refreshControlSession(oldRequest) { true })
            val nextRequest = requireNotNull(manager.prepareControlSessionRefresh())
            assertTrue(manager.refreshControlSession(nextRequest) { true })
            manager.cancelControlSessionRefresh(oldRequest)
            assertSame(second, manager.captureAudioSocket())
            assertTrue(second.isConnected)
            assertEquals(0, socketShadow(second).closes.get())
        } finally { manager.disconnect(); original.close(); first.close(); second.close() }
    }

    @Test fun twoRequestsForTheSameOriginalSocketCreateOnlyOneReplacement() {
        val device = createDevice()
        val original = socket(connected = true)
        val replacement = socket()
        val replacementShadow = socketShadow(replacement)
        replacementShadow.blockConnect()
        val created = AtomicInteger()
        val manager = AACPManager(device, socketFactory = { created.incrementAndGet(); replacement })
        bind(manager, original)
        val first = requireNotNull(manager.prepareControlSessionRefresh())
        val second = requireNotNull(manager.prepareControlSessionRefresh())
        val firstResult = AtomicReference<Boolean?>()
        val secondResult = AtomicReference<Boolean?>()
        val a = thread { firstResult.set(manager.refreshControlSession(first) { true }) }
        var b: Thread? = null
        try {
            assertTrue(replacementShadow.connectEntered.await(2, TimeUnit.SECONDS))
            val waiting = CountDownLatch(1)
            b = thread { waiting.countDown(); secondResult.set(manager.refreshControlSession(second) { true }) }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            replacementShadow.unblockConnect()
            a.join(2_000); b.join(2_000)
            assertFalse(a.isAlive); assertFalse(b.isAlive)
            assertEquals(true, firstResult.get())
            assertEquals(false, secondResult.get())
            assertEquals(1, created.get())
            assertSame(replacement, manager.captureAudioSocket())
        } finally {
            manager.cancelControlSessionRefresh(first)
            replacement.close(); original.close(); a.join(2_000); b?.join(2_000)
        }
    }

    @Test fun realAllowOffWritesPersistOnlyOnSuccessAndFreshReportsWinEvenDuringTheWrite() {
        val device = createDevice()
        val replacement = socket()
        val manager = AACPManager(device, socketFactory = { replacement })
        val original = socket(connected = true)
        bind(manager, original)
        val id = ControlCommandIdentifier.ALLOW_OFF_OPTION
        fun report(source: BluetoothSocket = original) = manager.processPacket(byteArrayOf(4, 0, 4, 0, 9, 0, 0x34, 2, 0, 0, 0), source)
        val output = socketShadow(original).output
        try {
            report()
            assertEquals(false, device.settings.value.allowOffChoice)
            assertTrue(manager.sendControlCommand(id.value, byteArrayOf(1)))
            assertEquals(true, device.settings.value.allowOffChoice)
            assertArrayEquals(byteArrayOf(2), device.state.value.controlStates[id])
            assertArrayEquals(byteArrayOf(1), device.state.value.requestedControls[id])

            // A stale cached report must not replace a newer silent choice after app restart.
            val reloaded = createDevice()
            val listening = ControlCommandIdentifier.LISTENING_MODE
            reloaded.loadInitialState(AppleState(controlStates = mapOf(id to byteArrayOf(2), listening to byteArrayOf(4))),
                device.settings.value, fixtureMetadata())
            assertFalse(id in reloaded.state.value.controlStates)
            assertArrayEquals(byteArrayOf(4), reloaded.state.value.controlStates[listening])
            assertEquals(true, reloaded.state.value.effectiveAllowOff(reloaded.settings.value, "A3063"))
            assertNull("A separate pair must not inherit another device's choice", createDevice("00:11:22:33:44:66").settings.value.allowOffChoice)
            val unknownChoice = createDevice()
            unknownChoice.loadInitialState(AppleState(controlStates = mapOf(id to byteArrayOf(2))), AppleSettings(), fixtureMetadata())
            assertArrayEquals(byteArrayOf(2), unknownChoice.state.value.controlStates[id])
            val unsupported = createDevice()
            unsupported.loadInitialState(AppleState(controlStates = mapOf(id to byteArrayOf(2))),
                AppleSettings(allowOffChoice = true), AppleMetadata(modelNumber = "A2084"))
            assertArrayEquals(byteArrayOf(2), unsupported.state.value.controlStates[id])

            output.failWrites = true
            assertFalse(manager.sendControlCommand(id.value, byteArrayOf(2)))
            assertEquals(true, device.settings.value.allowOffChoice)
            output.failWrites = false
            output.beforeWrite = { report() }
            assertTrue(manager.sendControlCommand(id.value, byteArrayOf(1)))
            assertEquals(false, device.settings.value.allowOffChoice)
            assertFalse(id in device.state.value.requestedControls)
            assertTrue(manager.sendControlCommand(id.value, byteArrayOf(1)))
            val request = requireNotNull(manager.prepareControlSessionRefresh())
            assertTrue(manager.refreshControlSession(request) { true })
            assertEquals(true, device.state.value.effectiveAllowOff(device.settings.value, "A3063"))
            assertFalse("Retained old reports become cached during a planned refresh", id in device.state.value.controlStates)
            report(replacement)
            assertEquals(false, device.settings.value.allowOffChoice)
            assertEquals(false, device.state.value.effectiveAllowOff(device.settings.value, "A3063"))
        } finally { manager.disconnect(); original.close(); replacement.close() }
    }

    @Test fun repeatedSocketRetirementKeepsOnlyObservedPercentagesUntilFreshReportsReplaceThem() {
        val device = createDevice()
        val manager = device.aacp
        val observedAt = System.currentTimeMillis() - 2000
        val initial = setOf(Battery(BatteryComponent.LEFT, 0, BatteryStatus.CHARGING, observedAt),
            Battery(BatteryComponent.RIGHT, 70, BatteryStatus.CHARGING, observedAt),
            Battery(BatteryComponent.CASE, 60, BatteryStatus.CHARGING, observedAt),
            Battery(BatteryComponent.HEADSET, 0, BatteryStatus.DISCONNECTED),
            Battery(BatteryComponent.HEADSET, 0, BatteryStatus.UNKNOWN, observedAt),
            Battery(BatteryComponent.LEFT, 101, BatteryStatus.CHARGING, observedAt))
        device.loadInitialState(AppleState(battery = initial), AppleSettings(), fixtureMetadata())
        val sockets = mutableListOf<BluetoothSocket>()
        val unavailable = setOf(Battery(BatteryComponent.LEFT, 0, BatteryStatus.DISCONNECTED),
            Battery(BatteryComponent.RIGHT, 0, BatteryStatus.DISCONNECTED), Battery(BatteryComponent.CASE, 0, BatteryStatus.DISCONNECTED))
        try {
            repeat(3) {
                val socket = socket(connected = true).also { sockets += it }
                bind(manager, socket)
                assertTrue(manager.disconnect(socket))
                val cached = device.state.value.battery.associateBy { it.component }
                assertEquals(3, cached.size)
                assertEquals(0, cached[BatteryComponent.LEFT]?.level)
                assertEquals(70, cached[BatteryComponent.RIGHT]?.level)
                assertEquals(60, cached[BatteryComponent.CASE]?.level)
                assertTrue(cached.values.all { !it.present && it.status == BatteryStatus.DISCONNECTED && it.observedAt == observedAt })
                device.receiveNearbyBattery(unavailable)
                assertEquals(cached.values.toSet(), device.state.value.battery)
            }
            val freshAt = System.currentTimeMillis()
            device.receiveNearbyBattery(setOf(Battery(BatteryComponent.LEFT, 81, BatteryStatus.CHARGING, freshAt)))
            assertEquals(81, device.state.value.battery.first { it.component == BatteryComponent.LEFT }.level)
            val current = socket(connected = true).also { sockets += it }
            bind(manager, current)
            val before = device.state.value.battery
            device.receiveNearbyBattery(setOf(Battery(BatteryComponent.LEFT, 5, BatteryStatus.NOT_CHARGING, freshAt)))
            assertEquals("BLE must not replace a live AACP observation", before, device.state.value.battery)
            manager.processPacket(byteArrayOf(4, 0, 4, 0, 4, 0, 1, 2, 1, 72, 2, 1), current)
            assertEquals(72, device.state.value.battery.first { it.component == BatteryComponent.RIGHT }.level)
            val refreshed = device.state.value.battery
            assertFalse(manager.disconnect(sockets.first()))
            assertEquals("An old socket cannot invalidate replacement readings", refreshed, device.state.value.battery)
            device.updateSettings { it.copy(cacheDisconnectedComponentBattery = false) }
            assertTrue(manager.disconnect(current))
            assertTrue(device.state.value.battery.isEmpty())
        } finally { manager.disconnect(); sockets.forEach { it.close() } }
    }

    @Test fun failedRefreshRetainsPercentagesWithoutRetainingLiveCharging() {
        val device = createDevice()
        val observedAt = System.currentTimeMillis() - 1000
        device.loadInitialState(AppleState(battery = setOf(Battery(BatteryComponent.CASE, 62, BatteryStatus.CHARGING, observedAt))),
            AppleSettings(), fixtureMetadata())
        val original = socket(connected = true)
        val manager = AACPManager(device, socketFactory = { throw IOException("Test connect failure") })
        bind(manager, original)
        try {
            assertFalse(manager.refreshControlSession(requireNotNull(manager.prepareControlSessionRefresh())) { true })
            assertEquals(Battery(BatteryComponent.CASE, 62, BatteryStatus.DISCONNECTED, observedAt, present = false),
                device.state.value.battery.single())
        } finally { manager.disconnect(); original.close() }
    }

    // Keep unrelated initial ATT reads waiting in the AACP-only discovery tests.
    private fun createDevice(address: String = "00:11:22:33:44:55",
        initialState: ConnectionState = ConnectionState.CONNECTED): AppleDevice {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        return AppleDevice(context, adapter, adapter.getRemoteDevice(address), initialState).apply {
            loadInitialState(AppleState(), AppleSettings(), fixtureMetadata())
        }
    }

    private fun fixtureMetadata() = AppleMetadata(modelNumber = "A3063", version1 = "9A348")
    private fun socket(connected: Boolean = false) = Shadow.newInstanceOf(BluetoothSocket::class.java).also {
        if (connected) it.connect()
    }
    private fun socketShadow(socket: BluetoothSocket): RefreshSocketShadow = Shadow.extract(socket)
    private fun deviceShadow(device: BluetoothDevice): RefreshDeviceShadow = Shadow.extract(device)
    private fun bind(manager: AACPManager, socket: BluetoothSocket) {
        AACPManager::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(manager, socket)
    }
}

@Implements(BluetoothSocket::class)
class RefreshSocketShadow : ClosingBluetoothSocketShadow() {
    val connectEntered = CountDownLatch(1)
    val closes = AtomicInteger()
    val output = RefreshOutput()
    var afterConnectedCheck: (() -> Unit)? = null
    init { setOutputStream(output) }
    @Implementation public override fun connect() { connectEntered.countDown(); super.connect() }
    @Implementation public override fun isConnected(): Boolean {
        val connected = super.isConnected()
        afterConnectedCheck?.also { afterConnectedCheck = null; it() }
        return connected
    }
    protected override fun onClosing() {
        closes.incrementAndGet()
    }
}

class RefreshOutput : PipedOutputStream() {
    @Volatile var failWrites = false
    var beforeWrite: (() -> Unit)? = null
    var onFrame: ((String) -> Unit)? = null
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (failWrites) throw IOException("Test write failure")
        beforeWrite?.also { beforeWrite = null; it() }
        onFrame?.invoke(bytes.copyOfRange(offset, offset + length).toHexString())
    }
    override fun flush() = Unit
}

@Implements(BluetoothDevice::class)
class RefreshDeviceShadow : ShadowBluetoothDevice() {
    val disconnects = AtomicInteger()
    @Implementation fun disconnect(): Int { disconnects.incrementAndGet(); return 0 }
}
