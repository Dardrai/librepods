package me.kavishdevar.librepods.core.bluetooth.att

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID

class ATTManagerTest {
    private fun transparency(): ByteArray = ByteArray(104)

    private class Transport(override val receiveMtu: Int = 256, override val transmitMtu: Int = 256) : ATTTransport {
        @Volatile override var connected = false
        val requests = mutableListOf<ByteArray>()
        val replies = LinkedBlockingQueue<ByteArray>()
        val closed = CountDownLatch(1)
        var connectAction: (() -> Unit)? = null
        var onRead: (() -> Unit)? = null
        var reply: (ByteArray) -> ByteArray? = { null }
        override fun connect() { connectAction?.invoke(); if (closed.count == 0L) error("closed"); connected = true }
        override fun read(buffer: ByteArray): Int {
            onRead?.invoke()
            val pdu = replies.take()
            if (pdu.isEmpty()) return -1
            require(pdu.size <= buffer.size)
            pdu.copyInto(buffer)
            return pdu.size
        }
        override fun write(pdu: ByteArray) {
            check(connected)
            synchronized(requests) { requests += pdu.copyOf() }
            reply(pdu)?.let(replies::put)
        }
        override fun close() { connected = false; closed.countDown(); replies.offer(byteArrayOf()) }
    }

    private fun settingPage(handle: Int = 0x35, properties: Int = 0x0a): ByteArray =
        byteArrayOf(9, 21, 0x30, 0, properties.toByte(), handle.toByte(), (handle ushr 8).toByte()) + ATTHandle.TRANSPARENCY.uuid!!.attBytes()

    private suspend fun silentFixture(
        states: List<Int>,
        properties: Int = 0x16,
        duplicate: Boolean = false,
        mode: Boolean = true,
        discover: Boolean = true,
        test: suspend (ATTManager, Transport, AtomicReference<ATTOwner>) -> Unit,
    ) {
        val socket = Transport()
        val owner = AtomicReference(ATTOwner(Any(), 1))
        val manager = ATTManager({ owner.get() }, { socket })
        val uuid = UUID.fromString("a4120001-95c5-4d6f-9098-0f0b41457e0a").attBytes()
        val fitting = byteArrayOf(9, 21, 0x21, 1, 0x16, 0x22, 1) + ATTHandle.HEARING_AID.uuid!!.attBytes()
        val first = if (mode) byteArrayOf(0x24, 1, properties.toByte(), 0x25, 1) + uuid else byteArrayOf()
        val second = if (duplicate) byteArrayOf(0x28, 1, 0x16, 0x29, 1) + uuid else byteArrayOf()
        val replies = ArrayDeque(states)
        socket.reply = { request -> when (request[0].toInt()) {
            6 -> byteArrayOf(7, 0x20, 1, 0x40, 1)
            8 -> if (request.u16(1) <= 0x121) fitting + first + second else byteArrayOf(1, 8, 0x40, 1, 10)
            10 -> {
                assertEquals(0x125, request.u16(1))
                val value = replies.removeFirst()
                if (value == -1) null else byteArrayOf(11, value.toByte())
            }
            0x52 -> {
                assertEquals(0x125, request.u16(1))
                assertEquals(4, request.size)
                null
            }
            else -> error("Unexpected ATT operation")
        } }
        try {
            // A normal settings request opens and discovers the bearer. No fitting read is needed.
            if (discover) {
                assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY))
                assertNotNull(manager.sessionToken())
            }
            test(manager, socket, owner)
            assertTrue(replies.isEmpty())
            assertFalse(socket.requests.any { it[0] in byteArrayOf(10, 0x12, 0x52) && it.u16(1) == 0x122 })
        } finally { manager.disconnect() }
    }

    private fun Transport.commands() = requests.filter { it.first().toInt() == 0x52 }.map { it[3].toInt() }

    @Test fun diagnosticsAreOptionalReadOnlyAndNeverRequestASelfCheck() = runBlocking {
        val uuid = UUID.fromString("a4120002-95c5-4d6f-9098-0f0b41457e0a").attBytes()
        val products = mapOf("ok" to 0x2027, "lightning" to 0x2014, "usb" to 0x2024, "anc" to 0x201b)
        for (scenario in products.keys + listOf("missing", "ambiguous", "notify", "short", "wrongVersion", "lost", "busy", "error", "mtu")) {
            val socket = Transport(receiveMtu = if (scenario == "mtu") 72 else 256)
            var owner = ATTOwner(Any(), 1)
            val manager = ATTManager({ owner }, { socket })
            val props = if (scenario == "notify") 16 else 0x1e
            val first = if (scenario == "missing") byteArrayOf() else byteArrayOf(0x24, 1, props.toByte(), 0x25, 1) + uuid
            val extra = if (scenario == "ambiguous") byteArrayOf(0x28, 1, 2, 0x29, 1) + uuid else byteArrayOf()
            val page = byteArrayOf(9, 21, 0x21, 1, 2, 0x22, 1) + ATTHandle.HEARING_AID.uuid!!.attBytes()
            socket.reply = { pdu -> when (pdu[0].toInt()) {
                6 -> byteArrayOf(7, 0x20, 1, 0x40, 1)
                8 -> if (pdu.u16(1) <= 0x121) page + first + extra else byteArrayOf(1, 8, 0x40, 1, 10)
                10 -> {
                    if (scenario == "lost") owner = ATTOwner(Any(), 2)
                    if (scenario == "error") byteArrayOf(1, 10, 0x25, 1, 2)
                    else byteArrayOf(11, if (scenario == "wrongVersion") 7 else 8) +
                        ByteArray(if (scenario == "short") 69 else 70).apply {
                            this[0] = 1 // Left timestamp only. The right ear has no saved result.
                            this[17] = 2 // Bit 9 of the left result.
                            this[26] = 44
                        }
                }
                else -> error("Unexpected command")
            } }
            try {
                val value = manager.readSavedDiagnostics(products[scenario] ?: 0x2027) { scenario != "busy" }
                assertEquals(scenario, scenario in products, value != null)
                if (value != null) {
                    if (scenario == "anc") {
                        assertEquals(listOf(44, 0, 0), value.left.ancScores)
                        assertNull(value.left.componentFlags)
                    } else {
                        assertEquals(true, value.left.componentFlags?.get("speaker"))
                        assertNull(value.left.ancScores)
                    }
                    assertNull(value.right.componentFlags)
                    assertNull(value.right.ancScores)
                }
                val reads = socket.requests.filter { it.first().toInt() == 10 }
                assertTrue(socket.requests.all { it.first().toInt() in listOf(6, 8, 10) })
                assertTrue(reads.all { it.u16(1) == 0x125 })
                assertEquals(scenario, if (scenario in listOf("missing", "ambiguous", "notify", "busy", "mtu")) 0 else 1, reads.size)
                if (scenario in listOf("short", "error", "wrongVersion")) assertNotNull(manager.sessionToken())
            } finally { manager.disconnect() }
        }
    }

    @Test fun ordinaryReferenceRequiresFreshOffAndNeverWrites() = runBlocking {
        silentFixture(listOf(1, 3, 0), discover = false) { manager, socket, _ ->
            assertFalse(manager.modeIsOff { false })
            assertTrue(socket.requests.isEmpty())
            assertFalse(manager.modeIsOff { true })
            assertNotNull(manager.sessionToken())
            assertFalse(manager.modeIsOff { true })
            assertTrue(manager.modeIsOff { true })
            assertTrue(socket.commands().isEmpty())
        }
    }

    @Test fun silentModeRequiresUniqueReadAndCommandDeclarationAndFreshZero() = runBlocking {
        val unavailable: suspend (ATTManager, Transport, AtomicReference<ATTOwner>) -> Unit = { manager, socket, _ ->
            assertEquals(SilentModeResult.UNAVAILABLE, manager.withSilentMode({ true }) { fail() })
            assertTrue(socket.commands().isEmpty())
        }
        silentFixture(emptyList(), mode = false, test = unavailable)
        silentFixture(emptyList(), duplicate = true, test = unavailable)
        silentFixture(emptyList(), properties = 0x0a, test = unavailable)
        silentFixture(emptyList(), properties = 0x04, test = unavailable)
        for (state in listOf(1, 3)) silentFixture(listOf(state)) { manager, socket, _ ->
            assertEquals(SilentModeResult.BUSY, manager.withSilentMode({ true }) { fail() })
            assertTrue(socket.commands().isEmpty())
        }
    }

    @Test fun silentModePollsThroughTransitionAndDisarmsHeartbeatBeforeCleanup() = runBlocking {
        silentFixture(listOf(0, 3, 1, 1, 3, 0)) { manager, socket, _ ->
            lateinit var stale: () -> Boolean
            val result = manager.withSilentMode({ true }) { heartbeat ->
                stale = heartbeat
                assertTrue(heartbeat())
                assertEquals(SilentModeResult.BUSY, manager.withSilentMode({ true }) { fail() })
            }
            assertEquals(SilentModeResult.RESTORED, result)
            assertFalse(stale())
            assertEquals(listOf(1, 2, 0), socket.commands())
        }
    }

    @Test fun silentModeCleanupSurvivesCancellationAndLostAdmission() = runBlocking {
        silentFixture(listOf(0, 1, 0)) { manager, socket, _ ->
            val started = CompletableDeferred<Unit>()
            var admitted = true
            val job = launch {
                manager.withSilentMode({ admitted }) {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            withTimeout(3_000) { started.await() }
            admitted = false
            job.cancelAndJoin()
            assertEquals(listOf(1, 0), socket.commands())
        }
    }

    @Test fun silentModeNeverUsesAReplacementOrClaimsUnverifiedRestoration() = runBlocking {
        silentFixture(listOf(0, 1)) { manager, socket, owner ->
            val result = manager.withSilentMode({ true }) { heartbeat ->
                owner.set(ATTOwner(Any(), 2))
                assertFalse(heartbeat())
            }
            assertEquals(SilentModeResult.UNCONFIRMED, result)
            assertEquals(listOf(1), socket.commands())
        }
        silentFixture(listOf(0, 4, 0)) { manager, socket, _ ->
            assertEquals(SilentModeResult.ENABLE_FAILED, manager.withSilentMode({ true }) { fail() })
            assertEquals(listOf(1, 0), socket.commands())
        }
        silentFixture(listOf(0, -1)) { manager, socket, _ ->
            assertEquals(SilentModeResult.UNCONFIRMED, manager.withSilentMode({ true }) { fail() })
            assertEquals(listOf(1, 0), socket.commands())
            assertNull(manager.sessionToken())
        }
        silentFixture(listOf(0, 1, 4)) { manager, socket, _ ->
            assertEquals(SilentModeResult.UNCONFIRMED, manager.withSilentMode({ true }) {})
            assertEquals(listOf(1, 0), socket.commands())
        }
    }

    private fun script(transport: Transport, initial: ByteArray = transparency(), properties: Int = 0x0a): AtomicReference<ByteArray> {
        val value = AtomicReference(initial.copyOf())
        transport.reply = { request -> when (request[0].toInt() and 255) {
            6 -> byteArrayOf(7, 0x20, 0, 0x40, 0)
            8 -> if (request.u16(1) <= 0x30) settingPage(properties = properties) else byteArrayOf(1, 8, 0x40, 0, 0x0a)
            0x0a -> { assertEquals(0x35, request.u16(1)); byteArrayOf(0x0b) + value.get() }
            0x12 -> { assertEquals(0x35, request.u16(1)); value.set(request.copyOfRange(3, request.size)); byteArrayOf(0x13) }
            0x52 -> { value.set(request.copyOfRange(3, request.size)); null }
            else -> error("Unexpected ATT opcode")
        } }
        return value
    }

    private fun loudSoundScript(transport: Transport, initial: ByteArray = byteArrayOf(0), properties: Int = 6): AtomicReference<ByteArray> {
        val value = AtomicReference(initial.copyOf())
        transport.reply = { request -> when (request[0].toInt() and 255) {
            6 -> byteArrayOf(7, 0x20, 1, 0x40, 1)
            8 -> if (request.u16(1) <= 0x130)
                byteArrayOf(9, 21, 0x30, 1, properties.toByte(), 0x35, 1) +
                    UUID.fromString("a48fec08-3921-43db-82aa-afbce8ebb4fb").attBytes()
                else byteArrayOf(1, 8, 0x40, 1, 0x0a)
            0x0a -> { assertEquals(0x135, request.u16(1)); byteArrayOf(0x0b) + value.get() }
            0x52 -> { assertEquals(0x135, request.u16(1)); value.set(request.copyOfRange(3, request.size)); null }
            else -> error("Unexpected Loud Sound Reduction ATT opcode")
        } }
        return value
    }

    @Test fun loudSoundReductionUsesDiscoveredCommandOnlyHandleAndFreshBooleanReadback() = runBlocking {
        val socket = Transport(48, 48)
        loudSoundScript(socket)
        val owner = ATTOwner(Any(), 1)
        val manager = ATTManager({ owner }, { socket })
        try {
            assertFalse(manager.available(ATTHandle.LOUD_SOUND_REDUCTION))
            var baseline = manager.readCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION)!!
            assertArrayEquals(byteArrayOf(0), baseline)
            assertTrue(manager.available(ATTHandle.LOUD_SOUND_REDUCTION))
            assertFalse(manager.available)
            for (value in listOf(1, 0)) {
                val requested = byteArrayOf(value.toByte())
                val before = socket.requests.size
                assertTrue(manager.writeCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION, requested, baseline) { true })
                assertEquals(listOf(0x0a, 0x52, 0x0a), socket.requests.drop(before).map { it[0].toInt() and 255 })
                assertArrayEquals(requested, manager.readCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION))
                baseline = requested
            }
            assertFalse(socket.requests.any { it[0] == 0x12.toByte() || it.size >= 3 && it.u16(1) == 0x1b })
        } finally { manager.disconnect() }
    }

    @Test fun loudSoundReductionReadOnlyCharacteristicCannotBecomeWritable() = runBlocking {
        val socket = Transport(48, 48)
        loudSoundScript(socket, properties = 2)
        val owner = ATTOwner(Any(), 1)
        val manager = ATTManager({ owner }, { socket })
        try {
            val baseline = manager.readCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION)!!
            assertFalse(manager.available(ATTHandle.LOUD_SOUND_REDUCTION))
            assertFalse(manager.writeCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION, byteArrayOf(1), baseline) { true })
            assertFalse(socket.requests.any { it[0] in byteArrayOf(0x12, 0x52) })
        } finally { manager.disconnect() }
    }

    @Test fun loudSoundReductionRejectsMalformedReadsAndWrites() = runBlocking {
        val invalidValues = listOf(byteArrayOf(), byteArrayOf(2), byteArrayOf(-1), byteArrayOf(0, 0), ByteArray(104))
        for (invalid in invalidValues) {
            val socket = Transport()
            val value = loudSoundScript(socket)
            val owner = ATTOwner(Any(), 1)
            val manager = ATTManager({ owner }, { socket })
            try {
                val baseline = manager.readCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION)!!
                val before = socket.requests.size
                assertFalse(manager.writeCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION, invalid, baseline) { true })
                assertFalse(manager.writeCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION, byteArrayOf(1), invalid) { true })
                assertEquals(before, socket.requests.size)
                value.set(invalid)
                assertNull(manager.readCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION))
                assertFalse(manager.canRetryRead())
                assertFalse(socket.requests.any { it[0] in byteArrayOf(0x12, 0x52) })
            } finally { manager.disconnect() }
        }
    }

    @Test fun loudSoundReductionCannotConfirmAnUnchangedOrMalformedReadbackOrAChangedBaseline() = runBlocking {
        for (failure in listOf("unchanged", "malformed", "baseline")) {
            val socket = Transport()
            val value = loudSoundScript(socket)
            val owner = ATTOwner(Any(), 1)
            val manager = ATTManager({ owner }, { socket })
            try {
                val baseline = manager.readCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION)!!
                val base = socket.reply
                socket.reply = { request -> if (request[0] == 0x52.toByte()) {
                    value.set(if (failure == "malformed") byteArrayOf(2) else baseline)
                    null
                } else base(request) }
                if (failure == "baseline") value.set(byteArrayOf(1))
                assertFalse(manager.writeCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION, byteArrayOf(1), baseline) { true })
                assertEquals(if (failure == "baseline") 0 else 1, socket.requests.count { it[0] == 0x52.toByte() })
                if (failure != "baseline") {
                    assertFalse(manager.canRetryRead())
                    assertNull(manager.readCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION))
                }
            } finally { manager.disconnect() }
        }
    }

    @Test fun dynamicDiscoveryRequiresFullFreshReadBeforeVerifiedWrite() = runBlocking {
        val socket = Transport()
        script(socket)
        val owner = ATTOwner(Any(), 1)
        val manager = ATTManager({ owner }, { socket })
        try {
            assertFalse(manager.available)
            assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, transparency(), transparency()) { true })
            val baseline = manager.readCharacteristic(ATTHandle.TRANSPARENCY)!!
            assertTrue(manager.available)
            val token = manager.sessionToken()
            val next = baseline.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(36, .25f) }
            assertTrue(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, next, baseline) { manager.ownsSession(token) })
            assertArrayEquals(next, manager.readCharacteristic(ATTHandle.TRANSPARENCY))
            assertTrue(socket.requests.filter { it[0] == 0x12.toByte() }.all { it.u16(1) == 0x35 })
            assertFalse(socket.requests.any { it[0] in byteArrayOf(2, 0x16, 0x18) })
        } finally { manager.disconnect() }
    }

    @Test fun aBusyReadCannotConsumeAnAttemptBeforeAttAdmission() = runBlocking {
        val socket = Transport().also { script(it) }
        val owner = ATTOwner(Any(), 1)
        var attempts = 0
        var starts = 0
        val manager = ATTManager({ owner }, { starts++; socket })
        try {
            assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY, { false }) { attempts++ })
            assertEquals(0, attempts)
            assertEquals(0, starts)
            assertNotNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY, { true }) { attempts++ })
            assertEquals(1, attempts)
            assertEquals(1, starts)
        } finally { manager.disconnect() }
    }

    @Test fun commandOnlyPropertyStillRequiresActualReadbackAndReadOnlyPropertyNeverWrites() = runBlocking {
        for (properties in listOf(2, 6)) {
            val socket = Transport()
            script(socket, properties = properties)
            val owner = ATTOwner(Any(), 1)
            val manager = ATTManager({ owner }, { socket })
            try {
                val baseline = manager.readCharacteristic(ATTHandle.TRANSPARENCY)!!
                val next = baseline.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(100, .5f) }
                assertEquals(properties == 6, manager.available)
                assertEquals(properties == 6, manager.writeCharacteristic(ATTHandle.TRANSPARENCY, next, baseline) { true })
                assertEquals(properties == 6, socket.requests.any { it[0] == 0x52.toByte() })
            } finally { manager.disconnect() }
        }
    }

    @Test fun protectedReadErrorDoesNotRetryOrClaimAvailability() = runBlocking {
        val socket = Transport()
        script(socket)
        val base = socket.reply
        socket.reply = { request -> if (request[0] == 0x0a.toByte()) byteArrayOf(1, 0x0a, 0x35, 0, 0x0e) else base(request) }
        val starts = AtomicInteger()
        val owner = ATTOwner(Any(), 1)
        val manager = ATTManager({ owner }, { starts.incrementAndGet(); socket })
        assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY))
        assertFalse(manager.available)
        assertTrue(socket.closed.await(1, TimeUnit.SECONDS))
        repeat(3) { assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY)) }
        assertEquals(1, starts.get())
        assertFalse(socket.requests.any { it[0] in byteArrayOf(0x12, 0x52) })
    }

    @Test fun transportLossCanReadOnOneFreshBearerWithoutChangingTheOwner() = runBlocking {
        for (failure in listOf("connect", "eof", "timeout")) {
            val old = Transport().also { script(it) }
            val base = old.reply
            if (failure == "connect") old.connectAction = { throw IOException("Temporary transport loss") }
            else old.reply = { request -> if (request[0] == 0x0a.toByte()) {
                if (failure == "eof") byteArrayOf() else null
            } else base(request) }
            val next = Transport().also { script(it) }
            val owner = ATTOwner(Any(), 1)
            val starts = AtomicInteger()
            val manager = ATTManager({ owner }, { if (starts.getAndIncrement() == 0) old else next })
            try {
                assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY))
                assertTrue(old.closed.await(1, TimeUnit.SECONDS))
                assertTrue(manager.canRetryRead())
                assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY, { false }))
                assertEquals(1, starts.get())
                assertArrayEquals(transparency(), manager.readCharacteristic(ATTHandle.TRANSPARENCY))
                assertTrue(manager.available)
                assertEquals(2, starts.get())
                assertTrue(next.requests.any { it[0] == 6.toByte() })
                assertFalse(next.requests.any { it[0] in byteArrayOf(0x12, 0x52) })
            } finally { manager.disconnect() }
        }
    }

    @Test fun repeatedTransportLossExhaustsTheSameOwnerBudget() = runBlocking {
        val owner = AtomicReference(ATTOwner(Any(), 1))
        val starts = AtomicInteger()
        val manager = ATTManager({ owner.get() }, {
            starts.incrementAndGet()
            Transport().apply { connectAction = { throw IOException("Offline") } }
        })
        repeat(5) { assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY)) }
        assertEquals(3, starts.get())
        assertFalse(manager.canRetryRead())
        owner.set(ATTOwner(Any(), 2))
        assertFalse(manager.canRetryRead())
        assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY))
        assertEquals(4, starts.get())
        manager.disconnect()
    }

    @Test fun completedReadSurvivesPeerCloseWithoutKeepingTheBearerWritable() = runBlocking {
        val old = Transport().also { script(it) }
        val base = old.reply
        old.reply = { request -> if (request[0] == 0x0a.toByte()) {
            old.replies.put(base(request)!!)
            old.replies.put(byteArrayOf())
            assertTrue(old.closed.await(1, TimeUnit.SECONDS))
            null
        } else base(request) }
        val next = Transport().also { script(it) }
        val owner = ATTOwner(Any(), 1)
        val starts = AtomicInteger()
        val manager = ATTManager({ owner }, { if (starts.getAndIncrement() == 0) old else next })
        try {
            assertArrayEquals(transparency(), manager.readCharacteristic(ATTHandle.TRANSPARENCY))
            assertFalse(manager.available)
            assertNull(manager.sessionToken())
            assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, transparency(), transparency()) { true })
            assertTrue(manager.canRetryRead())
            assertArrayEquals(transparency(), manager.readCharacteristic(ATTHandle.TRANSPARENCY))
            assertTrue(manager.available)
            assertEquals(2, starts.get())
        } finally { manager.disconnect() }
    }

    @Test fun closedReadCannotSurviveExplicitCancellationOwnerChangeOrInvalidValue() = runBlocking {
        for (failure in listOf("disconnect", "owner", "admission", "truncated", "rejected")) {
            val socket = Transport().also { script(it) }
            val base = socket.reply
            val owner = AtomicReference(ATTOwner(Any(), 1))
            var admitted = true
            lateinit var manager: ATTManager
            socket.reply = { request -> if (request[0] == 0x0a.toByte()) {
                socket.replies.put(when (failure) {
                    "truncated" -> byteArrayOf(0x0b) + ByteArray(103)
                    "rejected" -> byteArrayOf(1, 0x0a, 0x35, 0, 0x0e)
                    else -> base(request)!!
                })
                socket.replies.put(byteArrayOf())
                assertTrue(socket.closed.await(1, TimeUnit.SECONDS))
                if (failure == "disconnect") manager.disconnect()
                if (failure == "owner") owner.set(ATTOwner(Any(), 2))
                if (failure == "admission") admitted = false
                null
            } else base(request) }
            manager = ATTManager({ owner.get() }, { socket })
            try {
                assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY, { admitted }))
                assertFalse(manager.available)
                assertNull(manager.sessionToken())
                assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, transparency(), transparency()) { true })
                if (failure != "owner" && failure != "admission") assertFalse(manager.canRetryRead())
            } finally { manager.disconnect() }
        }
    }

    @Test fun completedReadSurvivesSocketLossBeforeReaderObservesEof() = runBlocking {
        val socket = Transport().also { script(it) }
        val base = socket.reply
        val owner = ATTOwner(Any(), 1)
        val manager = ATTManager({ owner }, { socket })
        val replying = AtomicBoolean()
        val nextRead = CountDownLatch(1)
        socket.onRead = { if (replying.get()) nextRead.countDown() }
        socket.reply = { request -> if (request[0] == 0x0a.toByte()) {
            replying.set(true)
            socket.replies.put(base(request)!!)
            // The reader consumed the reply, then blocked on the next read before transport loss.
            assertTrue(nextRead.await(1, TimeUnit.SECONDS))
            socket.connected = false
            null
        } else base(request) }
        try {
            assertArrayEquals(transparency(), manager.readCharacteristic(ATTHandle.TRANSPARENCY))
            assertFalse(manager.available)
            assertNull(manager.sessionToken())
        } finally { manager.disconnect() }
    }

    @Test fun closeAfterPreWriteReadNeverSendsOrQuarantinesAnUnsentWrite() = runBlocking {
        val socket = Transport().also { script(it) }
        val owner = ATTOwner(Any(), 1)
        val manager = ATTManager({ owner }, { socket })
        try {
            val baseline = manager.readCharacteristic(ATTHandle.TRANSPARENCY)!!
            val next = baseline.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(36, .25f) }
            val base = socket.reply
            socket.reply = { request -> if (request[0] == 0x0a.toByte()) {
                socket.replies.put(base(request)!!)
                socket.replies.put(byteArrayOf())
                assertTrue(socket.closed.await(1, TimeUnit.SECONDS))
                null
            } else base(request) }
            assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, next, baseline) { true })
            assertTrue(manager.canRetryRead())
            assertFalse(manager.available)
            assertFalse(socket.requests.any { it[0] in byteArrayOf(0x12, 0x52) })
        } finally { manager.disconnect() }
    }

    @Test fun completedReadbackFollowedByCloseCannotConfirmOrRetryAWrite() = runBlocking {
        val socket = Transport().also { script(it) }
        val owner = ATTOwner(Any(), 1)
        val manager = ATTManager({ owner }, { socket })
        try {
            val baseline = manager.readCharacteristic(ATTHandle.TRANSPARENCY)!!
            val next = baseline.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(36, .25f) }
            val base = socket.reply
            var written = false
            socket.reply = { request ->
                if (request[0] == 0x12.toByte()) written = true
                if (request[0] == 0x0a.toByte() && written) {
                    socket.replies.put(base(request)!!)
                    socket.replies.put(byteArrayOf())
                    assertTrue(socket.closed.await(1, TimeUnit.SECONDS))
                    null
                } else base(request)
            }
            assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, next, baseline) { true })
            assertFalse(manager.canRetryRead())
            assertFalse(manager.available)
            assertEquals(1, socket.requests.count { it[0] == 0x12.toByte() })
        } finally { manager.disconnect() }
    }

    @Test fun malformedAndSecurityResponsesCannotOpenAReplacementBearer() = runBlocking {
        val replies = listOf(
            byteArrayOf(1, 0x0a, 0x35, 0, 5), byteArrayOf(1, 0x0a, 0x35, 0, 8),
            byteArrayOf(1, 0x0a, 0x35, 0, 0x0f), byteArrayOf(0x0b) + ByteArray(103), byteArrayOf(0x13)
        )
        for (response in replies) {
            val socket = Transport().also { script(it) }
            val base = socket.reply
            socket.reply = { if (it[0] == 0x0a.toByte()) response else base(it) }
            val owner = ATTOwner(Any(), 1)
            val starts = AtomicInteger()
            val manager = ATTManager({ owner }, { starts.incrementAndGet(); socket })
            assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY))
            assertFalse(manager.canRetryRead())
            repeat(3) { assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY)) }
            assertEquals(1, starts.get())
            assertTrue(socket.closed.await(1, TimeUnit.SECONDS))
        }
    }

    @Test fun uncertainWriteNeverRetriesOrEnablesReadRecovery() = runBlocking {
        val socket = Transport().also { script(it) }
        val owner = ATTOwner(Any(), 1)
        val starts = AtomicInteger()
        val manager = ATTManager({ owner }, { starts.incrementAndGet(); socket })
        val baseline = manager.readCharacteristic(ATTHandle.TRANSPARENCY)!!
        val next = baseline.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(36, .25f) }
        val base = socket.reply
        socket.reply = { if (it[0] == 0x12.toByte()) null else base(it) }
        assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, next, baseline) { true })
        assertFalse(manager.canRetryRead())
        assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY))
        assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, next, baseline) { true })
        assertEquals(1, starts.get())
        assertEquals(1, socket.requests.count { it[0] == 0x12.toByte() })
        assertTrue(socket.closed.await(1, TimeUnit.SECONDS))
    }

    @Test fun cancelledReadDoesNotReopenUntilAnAdmittedReadAndCannotPublishItsLateReply() = runBlocking {
        val old = Transport().also { script(it) }
        val entered = CountDownLatch(1)
        val base = old.reply
        old.reply = { if (it[0] == 0x0a.toByte()) { entered.countDown(); null } else base(it) }
        val expected = transparency().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(36, .25f) }
        val next = Transport().also { script(it, initial = expected) }
        val owner = ATTOwner(Any(), 1)
        val starts = AtomicInteger()
        val manager = ATTManager({ owner }, { if (starts.getAndIncrement() == 0) old else next })
        val read = launch { manager.readCharacteristic(ATTHandle.TRANSPARENCY) }
        while (entered.count != 0L) kotlinx.coroutines.yield()
        read.cancelAndJoin()
        try {
            assertTrue(old.closed.await(1, TimeUnit.SECONDS))
            assertTrue(manager.canRetryRead())
            assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY, { false }))
            assertEquals(1, starts.get())
            old.replies.offer(byteArrayOf(0x0b) + transparency())
            assertArrayEquals(expected, manager.readCharacteristic(ATTHandle.TRANSPARENCY))
            assertEquals(2, starts.get())
            assertTrue(manager.available)
        } finally { manager.disconnect() }
    }

    @Test fun negotiatedMtuNeverSplitsAWriteOrPadsATruncatedRead() = runBlocking {
        for ((rx, tx) in listOf(47 to 256, 256 to 47, 48 to 256, 256 to 106)) {
            val socket = Transport(rx, tx)
            script(socket, initial = if (minOf(rx, tx) == 48) ByteArray(47) else transparency())
            val owner = ATTOwner(Any(), 1)
            val manager = ATTManager({ owner }, { socket })
            try {
                val baseline = manager.readCharacteristic(ATTHandle.TRANSPARENCY)
                if (minOf(rx, tx) < 105) assertNull(baseline)
                assertFalse(manager.available)
                assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, transparency(), transparency()) { true })
                assertFalse(socket.requests.any { it[0] in byteArrayOf(0x12, 0x52) })
                assertTrue(socket.requests.all { it.size <= minOf(rx, tx) })
            } finally { manager.disconnect() }
        }
    }

    @Test fun cancellationClosesOnlyPendingAttSocketAndRetiredOwnerCannotPublishOrWrite() = runBlocking {
        val old = Transport()
        val entered = CountDownLatch(1)
        old.connectAction = { entered.countDown(); old.closed.await(2, TimeUnit.SECONDS) }
        val owner = AtomicReference(ATTOwner(Any(), 1))
        val next = Transport().also { script(it) }
        val starts = AtomicInteger()
        val manager = ATTManager({ owner.get() }, { if (starts.getAndIncrement() == 0) old else next })
        val read = launch { assertNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY)) }
        while (entered.count != 0L) kotlinx.coroutines.yield()
        read.cancelAndJoin()
        assertTrue(old.closed.await(1, TimeUnit.SECONDS))
        assertFalse(manager.available)
        owner.set(ATTOwner(Any(), 2))
        try {
            assertNotNull(manager.readCharacteristic(ATTHandle.TRANSPARENCY))
            val token = manager.sessionToken()
            owner.set(ATTOwner(Any(), 3))
            assertFalse(manager.ownsSession(token))
            assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, transparency(), transparency()) { true })
            assertFalse(next.requests.any { it[0] in byteArrayOf(0x12, 0x52) })
        } finally { manager.disconnect() }
    }

    @Test fun admissionChangingDuringFreshReadPreventsWrite() = runBlocking {
        val socket = Transport()
        script(socket)
        val owner = ATTOwner(Any(), 1)
        val manager = ATTManager({ owner }, { socket })
        var admitted = true
        try {
            val baseline = manager.readCharacteristic(ATTHandle.TRANSPARENCY)!!
            val base = socket.reply
            socket.reply = { request -> base(request).also { if (request[0] == 0x0a.toByte()) admitted = false } }
            assertFalse(manager.writeCharacteristic(ATTHandle.TRANSPARENCY, baseline, baseline) { admitted })
            assertFalse(socket.requests.any { it[0] in byteArrayOf(0x12, 0x52) })
        } finally { manager.disconnect() }
    }
}
