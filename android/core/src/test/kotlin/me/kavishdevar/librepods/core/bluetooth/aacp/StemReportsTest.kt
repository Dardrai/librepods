/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.ByteString
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorCommand
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDescriptor
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.devices.AppleState
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class StemReportsTest {
    private val reader = StemReports()
    private val driver = "06e0ff09ffa10176080095018101c0".hexToByteArray()
    private val relay = ("0600ff9501150026ff000a5100a1010901850176700082220109028502768000822201090385037690008222010904850476a000822201" +
        "0905850576b0008222010906850676c0008222010907850776d0008222010908850876e0008222010909850976c00a822201090a850a764800822201" +
        "090b850b767000822201090c850c768000822201090d850d769000822201090e850e76a000822201090f850f76b0008222010910851076c000822201" +
        "0911851176d0008222010912851276e00082220109d185d176980082220109d285d276d80082220109d385d3765000822201c0").hexToByteArray()
    private val force = "d23c729d09df00000000abf3fdffaaf3000001d20007000000003811".hexToByteArray()
    private val compact = "d53bfe9e09df0000000001000000000000000100000000000000c8fd7f048104020001".hexToByteArray()
    private val ied = "0600ff0937a101850105200a0e0395017520b1020600ff0925a1010600ff092585027630058102c0c0".hexToByteArray()
    private val wearOne = "02040110010203040506070801020304050607080101000000000000".hexToByteArray()
    private val wearThree = "02040110010203040506070801020304050607080303000000000000".hexToByteArray()
    private val earNotice = "0400040006000001".hexToByteArray()
    private val stage = "040004004b0002000109".hexToByteArray()
    private val contextFlag = "0400040052000300020101".hexToByteArray()

    private fun descriptor(service: Int, name: String, hid: ByteArray, location: Long = 2,
                           vendor: Long = 1452): SensorDescriptor {
        val out = ByteArrayOutputStream()
        fun number(n: Long) = ByteArray(8) { (n ushr (8 * it)).toByte() }
        fun item(kind: Int, bytes: ByteArray) {
            val length = if (kind == 4) 64 else bytes.size
            out.write(byteArrayOf(length.toByte(), 0, 0, kind.toByte()))
            out.write(bytes)
            while (out.size() % 4 != 0) out.write(0)
        }
        out.write("d300000004000081".hexToByteArray())
        item(9, "VendorID".toByteArray())
        item(4, number(vendor))
        item(9, "AccessoryService".toByteArray())
        item(9, name.toByteArray())
        item(9, "LocationID".toByteArray())
        item(4, number(location))
        item(9, "ReportDescriptor".toByteArray())
        item(10, hid)
        return SensorDescriptor.newBuilder().setServiceValue(service)
            .setSensorDescriptor(ByteString.copyFrom(out.toByteArray())).build()
    }

    private fun announce(seq: Int, vararg entries: SensorDescriptor) {
        val data = SensorDataWX.newBuilder().setSeq(seq).setLogType(3)
            .addAllSensorDescriptor(entries.toList()).build()
        reader.receive(data, byteArrayOf(), 0L, false)
    }

    private fun input(service: Int, value: ByteArray) =
        SensorDataWX.newBuilder().setCommand(SensorCommand.newBuilder()
            .setServiceValue(service).setPayload(ByteString.copyFrom(value))).build().toByteArray()

    private fun receive(body: ByteArray, now: Long = 100L, allowed: Boolean = true) {
        val data = byteArrayOf(16, 3) + body
        val wx = byteArrayOf(0, 0, 16, 0, data.size.toByte(), (data.size ushr 8).toByte()) + data
        reader.receive(SensorDataWX.parseFrom(data), wx, now, allowed)
    }

    private fun bind() {
        announce(3, descriptor(22, "drvcomm", driver))
        announce(6, descriptor(27, "neorelay", relay))
        assertEquals(22, reader.binding?.driver)
        assertEquals(27, reader.binding?.relay)
    }

    private fun boundServices(driverId: Int, relayId: Int) = listOf(
        StemService(driverId, "drvcomm", 2, bound = true),
        StemService(relayId, "neorelay", 2, bound = true),
    )

    @Test fun ordinaryCatalogAndDelayedProvidersStayDistinctWithoutDoubleCounting() {
        assertEquals(StemDiscovery.WAITING, reader.snapshot(0).discovery)
        val names = listOf("devmotion6", "activity", "SPL0", "HostLibHID", "HeartRate")
        val ordinary = names.mapIndexed { i, name -> descriptor(i + 1, name, driver) }
        val base = names.mapIndexed { i, name -> StemService(i + 1, name, 2) }
        announce(1, *ordinary.reversed().toTypedArray())
        announce(2, ordinary.first())
        assertEquals(StemTelemetry(serviceCount = 5, discovery = StemDiscovery.UNAVAILABLE, catalogType = 3,
            services = base), reader.snapshot(0))
        announce(3, descriptor(7, "drvcomm", driver))
        assertEquals(StemDiscovery.PARTIAL, reader.snapshot(0).discovery)
        announce(4, descriptor(9, "neorelay", relay, location = 1))
        assertEquals(StemDiscovery.MISMATCH, reader.snapshot(0).discovery)
        assertFalse(reader.snapshot(0).services.any { it.bound })
        assertNull(reader.binding)
        announce(5, descriptor(9, "neorelay", relay))
        assertEquals(StemTelemetry(location = 2, serviceCount = 7, catalogType = 3,
            providerGeneration = 1L, services = base + boundServices(7, 9)), reader.snapshot(0))
        announce(6, ordinary.first(), ordinary.first())
        assertEquals(StemTelemetry(discovery = StemDiscovery.INVALID, catalogType = 3), reader.snapshot(0))
        announce(1, *ordinary.toTypedArray())
        assertEquals(5, reader.snapshot(0).serviceCount)
        assertNull(reader.binding)
    }

    @Test fun serviceDetailsAreBoundedImmutableAndOnlyRebuiltWhenTheCatalogChanges() {
        reader.subscribe()
        bind()
        val before = reader.snapshot(0).services
        receive(input(27, force))
        assertSame(before, reader.snapshot(100L).services)
        assertThrows(UnsupportedOperationException::class.java) {
            (before as MutableList<StemService>).clear()
        }
        announce(7, descriptor(27, "untrusted label", relay), descriptor(1, "analytics", driver, vendor = 0),
            descriptor(9, "ied", driver, location = 0x100000001L),
            descriptor(2, "comm", ByteArray(16_385)))
        assertEquals(boundServices(22, 27), before)
        assertEquals(listOf(StemService(1, null), StemService(2, null), StemService(9, "ied"),
            StemService(22, "drvcomm", 2), StemService(27, null)), reader.snapshot(100L).services)
        announce(1, descriptor(1, "gyro", driver, location = 1))
        assertEquals(listOf(StemService(1, "gyro", 1)), reader.snapshot(100L).services)
        reader.clearForPrimary()
        assertTrue(reader.snapshot(100L).services.isEmpty())
    }

    @Test fun watchingDiscoveryDoesNotWriteAndRetirementOutlivesMicResume() = runBlocking {
        var writes = 0
        val manager = RTBuddyManager({ writes++; true }, { writes++; true }, { true }, { 9 },
            { _, _ -> }, {}, {}, {}, stemAllowed = { true })
        manager.use {
            suspend fun state() = it.observeStemTelemetry().first().discovery
            assertEquals(StemDiscovery.WAITING, state())
            it.setSuspended(true)
            assertEquals(StemDiscovery.SUSPENDED, state())
            it.retireStemProvider()
            it.setSuspended(false)
            assertEquals(StemDiscovery.RETIRED, state())
            assertEquals(0, writes)
        }
    }

    @Test fun swapClearsThePrimaryHintWithoutInventingANewEarMapping() {
        fun role(value: Byte) = AACPPacket.createUnknownPacket(MessageOpcode.BUD_ROLE, byteArrayOf(value, 0, 0, 0))
        val right = AppleState().withBudRole(role(2))
        val pending = right.withBudRole(null)
        assertTrue(pending.budRoleRaw.isEmpty())
        assertFalse(pending.leftIsPrimary)
        val left = pending.withBudRole(role(1))
        assertEquals(1, left.budRoleRaw.first())
        assertTrue(left.leftIsPrimary)
    }

    @Test fun caseTransitionsExpireConfirmationsEvenBetweenViewerSamples() = runBlocking {
        val manager = RTBuddyManager({ true }, { false }, { true }, { 9 },
            { _, _ -> }, {}, {}, {}, stemAllowed = { true }, stemIdle = { true })
        manager.use {
            suspend fun read() = manager.observeStemTelemetry().first()
            val armed = read()
            assertTrue(manager.canDiscoverStemProviders())
            manager.setStemInCase(true)
            assertFalse(manager.canDiscoverStemProviders())
            manager.setStemInCase(false)
            assertTrue(read().primaryGeneration > armed.primaryGeneration)
            assertTrue(manager.canDiscoverStemProviders())
            manager.retireStemProvider()
            manager.setStemInCase(true)
            assertEquals(StemDiscovery.SUSPENDED, read().discovery)
            assertFalse(manager.canDiscoverStemProviders(reopen = true))
            manager.setStemInCase(false)
            assertEquals(StemDiscovery.RETIRED, read().discovery)
        }
    }

    @Test fun closingTheCaseDuringSetupAllowsOnlyRestorationOnTheOriginalPeer() = runBlocking {
        val writes = mutableListOf<Int>()
        var selector = 5
        var seq = 1
        lateinit var manager: RTBuddyManager
        manager = RTBuddyManager({ true }, { false }, { true }, { 9 }, { _, _ -> }, {}, {}, {},
            stemAllowed = { true }, stemIdle = { true }, stemWrite = { frame, permit ->
                check(permit())
                val body = frame.copyOfRange(14, frame.size)
                val set = body[0].toInt() == 0x42
                val id = body[if (set) 8 else 7]
                val payload = byteArrayOf(8, body[3]) + if (set) {
                    check(id == 0xd1.toByte())
                    selector = body[9].toInt()
                    writes.add(selector)
                    if (selector == 1) manager.setStemInCase(true)
                    byteArrayOf()
                } else {
                    byteArrayOf(26, 2, id, if (id == 0xd1.toByte()) selector.toByte() else 0)
                }
                val ack = byteArrayOf(16, 3, if (set) 74 else 90, payload.size.toByte()) + payload
                manager.feed(StemProbe.envelope(++seq, ack))
                true
            })
        manager.use {
            manager.feed(wx(seq, descriptor(22, "drvcomm", driver), descriptor(27, "neorelay", relay)))
            val snapshot = manager.observeStemTelemetry().first()
            manager.stemProbe.start(snapshot.primaryGeneration, checkNotNull(snapshot.providerGeneration))
            withTimeout(5_000) {
                manager.stemProbe.state.first { it != StemTestState.CHECKING && it != StemTestState.RESTORING }
            }
            assertEquals(StemTestState.STOPPED, manager.stemProbe.state.value)
            assertEquals(listOf(1, 5), writes)
            assertEquals(StemDiscovery.SUSPENDED, manager.observeStemTelemetry().first().discovery)
            manager.setStemInCase(false)
            assertEquals(StemDiscovery.READY, manager.observeStemTelemetry().first().discovery)
        }
    }

    private fun wx(seq: Int, vararg entries: SensorDescriptor) = wxFrame(
        SensorDataWX.newBuilder().setSeq(seq).setLogType(3).addAllSensorDescriptor(entries.toList()).build().toByteArray())

    private fun wxFrame(body: ByteArray) = "04000400170000001000".hexToByteArray() +
        byteArrayOf(body.size.toByte(), (body.size ushr 8).toByte()) + body

    @Test fun wearRequiresVerifiedPairAndOneMatchingIedDescriptor() {
        reader.subscribe()
        announce(1, descriptor(7, "ied", ied))
        assertNull(reader.snapshot(0).wear)
        bind()
        assertEquals(7, reader.snapshot(0).wear?.service)
        for (invalid in listOf(
            descriptor(7, "ied", ied, location = 1),
            descriptor(7, "ied", ied, vendor = 0),
            descriptor(7, "neo", ied),
            descriptor(7, "ied", ied.copyOf(40)),
            descriptor(7, "ied", ied.clone().apply { this[12] = 0 }),
        )) {
            announce(7, invalid)
            assertNull(reader.snapshot(0).wear)
            assertNotNull(reader.binding)
        }
        announce(8, descriptor(7, "ied", ied), descriptor(31, "ied", ied))
        assertNull(reader.snapshot(0).wear)
        announce(9, descriptor(7, "neo", ied))
        assertEquals(31, reader.snapshot(0).wear?.service)
        announce(10, descriptor(27, "neorelay", driver))
        assertNull(reader.snapshot(0).wear)
    }

    @Test fun onlyKnownWxReplyTypesCanCompletePendingReadAndBatchedInputSurvives() {
        bind()
        reader.subscribe()
        announce(7, descriptor(7, "ied", ied))
        val wear = requireNotNull(reader.wear)
        val reply = "5a0608071a02d901".hexToByteArray()
        fun feed(type: Int) {
            val data = byteArrayOf(8, 63, 16, type.toByte()) + input(7, wearThree) + input(27, force) + reply
            val wx = byteArrayOf(0, 0, 16, 0, data.size.toByte(), 0) + data
            reader.receive(SensorDataWX.parseFrom(data), wx, 10, true)
        }
        wear.request(0, true)
        feed(2)
        assertTrue(wear.reading(10))
        feed(1)
        assertEquals(1, wear.snapshot(10).state)
        assertEquals(1L, wear.snapshot(10).reports)
        assertEquals(0L, reader.snapshot(10).count)
        wear.request(10, true)
        feed(3)
        assertEquals(2L, wear.snapshot(10).reports)
        assertEquals(1L, reader.snapshot(10).count)
        assertEquals(WearSource.READ, wear.snapshot(10).source)
    }

    @Test fun batchedWearInputsCountTransitionsWithoutChangingRelayCharts() {
        bind()
        reader.subscribe()
        announce(7, descriptor(31, "ied", ied))
        receive(input(31, wearThree), allowed = false)
        receive(input(31, wearOne) + input(27, force) + input(31, wearOne) + input(31, wearThree) + input(7, wearOne))
        val sample = reader.snapshot(2_100L)
        assertEquals(listOf(-3), sample.force)
        assertEquals(1L, sample.count)
        val wear = requireNotNull(sample.wear)
        assertEquals(WearTelemetry(31, wear.generation, state = 3, hint = 0, source = WearSource.INPUT,
            reports = 3, changes = 1, ageSeconds = 2), wear)
        reader.unsubscribe()
        receive(input(31, wearOne))
        reader.subscribe()
        assertEquals(WearTelemetry(31, wear.generation), reader.snapshot(2_100L).wear)
    }

    private fun wearManager(sent: MutableList<String>, idle: AtomicBoolean = AtomicBoolean(true)) =
        RTBuddyManager({ sent.add(it.rawPacket.toHexString()) }, { sent.add(it.toHexString()) },
            { true }, { 9 }, { _, _ -> }, {}, {}, {}, stemAllowed = { true }, stemIdle = { idle.get() },
            stemWrite = { frame, permit -> permit() && sent.add(frame.toHexString()) })

    private fun catalog(seq: Int) = wx(seq, descriptor(22, "drvcomm", driver),
        descriptor(27, "neorelay", relay), descriptor(7, "ied", ied))

    @Test fun wearViewerOnlySendsAnExplicitGetAndRetiresRepliesOnProviderOrPrimaryChange() = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        val idle = AtomicBoolean(true)
        wearManager(sent, idle).use { manager ->
            val reply = "040004001700000010000d0008c73910035a0608071a02d901".hexToByteArray()
            val latest = MutableStateFlow(StemTelemetry())
            suspend fun await(predicate: (StemTelemetry) -> Boolean) = withTimeout(3_000) { latest.first { predicate(it) } }
            val watch = launch { manager.observeStemTelemetry().collect { latest.value = it } }
            try {
                manager.feed(catalog(1))
                val first = await { it.wear != null }
                val provider = requireNotNull(first.wear)
                assertEquals(WearTelemetry(7, provider.generation), provider)
                assertTrue(sent.isEmpty())
                idle.set(false)
                manager.readWearState(first.primaryGeneration, provider.generation)
                await { it.wear?.query == WearQuery.BUSY }
                assertTrue(sent.isEmpty())
                idle.set(true)
                manager.readWearState(first.primaryGeneration, provider.generation)
                await { it.wear?.query == WearQuery.READING }
                assertEquals(listOf("040004001700000010000b00080152070807100218d901"), sent)
                manager.feed(reply.clone().apply { this[20] = 8; this[24] = 3 }) // Wrong service.
                manager.feed(reply)
                val read = requireNotNull(await { it.wear?.source == WearSource.READ }.wear)
                assertNotNull(read.ageSeconds)
                assertEquals(WearTelemetry(7, provider.generation, state = 1, source = WearSource.READ,
                    ageSeconds = read.ageSeconds), read)

                manager.readWearState(first.primaryGeneration, provider.generation)
                await { it.wear?.query == WearQuery.READING }
                manager.feed(wx(8, descriptor(7, "ied", ied)))
                val next = await { (it.wear?.generation ?: provider.generation) != provider.generation }
                assertNull(next.wear?.state)
                manager.readWearState(next.primaryGeneration, provider.generation)
                manager.feed(reply)
                assertEquals(next.wear, manager.observeStemTelemetry().first().wear)
                manager.retireStemProvider()
                assertNull(await { it.discovery == StemDiscovery.RETIRED }.wear)
                manager.stemPrimarySettled()
                manager.feed(catalog(9))
                val fresh = await { it.primaryGeneration != first.primaryGeneration && it.wear != null }
                val after = requireNotNull(fresh.wear)
                manager.readWearState(first.primaryGeneration, after.generation)
                manager.feed(reply)
                assertEquals(after, manager.observeStemTelemetry().first().wear)
                watch.cancelAndJoin()
                manager.readWearState(fresh.primaryGeneration, after.generation)
                delay(250)
                assertEquals(listOf("040004001700000010000b00080152070807100218d901",
                    "040004001700000010000b00080252070807100218d901"), sent)
            } finally { watch.cancelAndJoin() }
        }
    }

    private suspend fun MutableStateFlow<WearLive?>.until(predicate: (WearLive) -> Boolean) =
        withTimeout(3_000) { requireNotNull(first { it != null && predicate(it) }) }

    @Test fun passiveWearSeparatesOrdinaryNoticesAndRawReportsAcrossPrimarySwap() = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        wearManager(sent).use { manager ->
            manager.setStemRole(2)
            manager.feed(catalog(1))
            val latest = MutableStateFlow<WearLive?>(null)
            val watch = launch { manager.observeWear(follow = false).collect { latest.value = it } }
            try {
                val first = latest.until { it.wear != null }
                assertEquals(2, first.role)
                assertEquals(3, first.serviceCount)
                repeat(2) { manager.noteWearPacket(earNotice) }
                manager.noteWearPacket(stage)
                manager.noteWearPacket(contextFlag)
                val ordinary = latest.until { it.contexts == 1 }
                assertEquals(2, ordinary.notices)
                assertEquals(1, ordinary.repeats)
                assertEquals(0, ordinary.primary)
                assertEquals(1, ordinary.secondary)
                assertEquals(1, ordinary.stages)
                assertEquals(1, ordinary.flag)
                assertNull(ordinary.wear?.state)
                manager.feed(wxFrame(byteArrayOf(8, 2, 16, 1) + input(7, wearOne) + input(27, force)))
                assertEquals(1, latest.until { it.inputs == 2 }.reports)
                manager.feed(wxFrame(byteArrayOf(8, 3, 16, 3) + input(7, wearOne.copyOf(27)) + input(7, wearThree)))
                val sample = latest.until { it.inputs == 4 }
                assertEquals(3, sample.candidates)
                assertEquals(2, sample.reports)
                assertEquals(3, sample.wear?.state)
                assertEquals(WearSource.INPUT, sample.wear?.source)
                manager.retireStemProvider()
                assertNull(latest.until { it.primaryGeneration != first.primaryGeneration }.wear)
                manager.stemPrimarySettled(changed = true)
                manager.setStemRole(1)
                manager.feed(catalog(4))
                val fresh = latest.until { it.role == 1 && it.wear != null }
                assertNull(fresh.wear?.state)
                assertNull(fresh.primary)
                assertNull(fresh.secondary)
                assertNull(fresh.flag)
                assertEquals(2, fresh.notices)
                assertEquals(2, fresh.reports)
                assertEquals(0, fresh.reads)
                assertTrue(sent.isEmpty())
            } finally { watch.cancelAndJoin() }
        }
    }

    @Test fun wearGateCheckUsesOnlyDriverGetAndDoesNotCountAsClassifierRead() = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        wearManager(sent).use { manager ->
            manager.setStemRole(1)
            manager.feed(catalog(1))
            val latest = MutableStateFlow<WearLive?>(null)
            val watch = launch { manager.observeWear(follow = false).collect { latest.value = it } }
            try {
                val bound = latest.until { it.wear != null }
                manager.checkWearGate(bound.primaryGeneration, requireNotNull(bound.wear).generation)
                latest.until { it.gateQuery == WearQuery.READING }
                manager.feed(StemProbe.envelope(2, "10035a0608161a028200".hexToByteArray()))
                val result = latest.until { it.gate == 0 }
                assertEquals(WearQuery.READY, result.gateQuery)
                assertEquals(0, result.reads)
                assertEquals(0, result.replies)
                assertNull(result.wear?.state)
                assertEquals(listOf("040004001700000010000b000801520708161002188201"), sent)
            } finally { watch.cancelAndJoin() }
        }
    }

    @Test fun followCoalescesEarEventsWithoutPollingAndStopsWhenHidden() = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        wearManager(sent).use { manager ->
            manager.setStemRole(1)
            manager.feed(catalog(1))
            val latest = MutableStateFlow<WearLive?>(null)
            val watch = launch { manager.observeWear(follow = true).collect { latest.value = it } }
            try {
                latest.until { it.wear != null }
                manager.noteWearPacket(stage)
                manager.noteWearPacket(contextFlag)
                delay(600)
                assertTrue(sent.isEmpty())
                manager.noteWearPacket(earNotice)
                manager.stemPrimarySettled(changed = true)
                manager.setStemRole(2)
                manager.feed(catalog(2))
                latest.until { it.role == 2 && it.wear != null }
                delay(600)
                assertTrue(sent.isEmpty())
                repeat(3) { manager.noteWearPacket(earNotice) }
                latest.until { it.reads == 1 }
                manager.feed(StemProbe.envelope(3, "10035a0608071a02d901".hexToByteArray()))
                assertEquals(1, latest.until { it.replies == 1 }.wear?.state)
                delay(1_300)
                assertEquals(1, sent.size)
                manager.noteWearPacket("0400040006000101".hexToByteArray())
            } finally { watch.cancelAndJoin() }
            manager.noteWearPacket(earNotice)
            delay(600)
            assertEquals(listOf("040004001700000010000b00080152070807100218d901"), sent)
        }
    }

    @Test fun newPrimaryDoesNotReuseOldSamplesAddressesOrGeneration() {
        reader.subscribe()
        bind()
        val former = requireNotNull(reader.binding)
        receive(input(27, force))
        reader.clearForPrimary()
        assertEquals(StemTelemetry(), reader.snapshot(100L))
        announce(9, descriptor(27, "neorelay", relay))
        assertNull(reader.binding)
        receive(input(27, force))
        assertEquals(0L, reader.snapshot(100L).count)
        announce(10, descriptor(22, "drvcomm", driver))
        assertNotEquals(former, requireNotNull(reader.binding))
    }

    @Test fun settledSwapAcceptsFreshProvidersOnlyAndNeverEnablesRawReports() = runBlocking {
        val sent = CopyOnWriteArrayList<String>()
        val manager = RTBuddyManager({ sent.add(it.rawPacket.toHexString()) }, { error("unexpected raw send") },
            { true }, { 9 }, { _, _ -> }, {}, {}, {}, stemAllowed = { true }, stemIdle = { true })
        manager.use {
            suspend fun read() = it.observeStemTelemetry().first()
            val oldDriver = descriptor(22, "drvcomm", driver)
            val oldRelay = descriptor(27, "neorelay", relay)
            assertTrue(it.requestDescriptors())
            it.feed(wx(1, oldDriver, oldRelay))
            assertEquals(2, read().location)
            it.retireStemProvider()
            it.feed(wx(2, oldDriver, oldRelay))
            assertEquals(StemDiscovery.RETIRED, read().discovery)
            assertFalse(it.canDiscoverStemProviders())
            assertTrue(it.canDiscoverStemProviders(reopen = true))
            it.stemPrimarySettled()
            it.feed(wx(3, descriptor(27, "neorelay", relay, 1)))
            assertEquals(StemDiscovery.PARTIAL, read().discovery)
            it.feed(wx(4, descriptor(22, "drvcomm", driver, 1)))
            val current = read()
            assertEquals(1, current.location)
            assertEquals(StemDiscovery.READY, current.discovery)
            it.stemPrimarySettled() // Repeated swap completion cannot retire new providers.
            assertEquals(current, read())
            assertEquals(StemTestState.READY, it.stemProbe.state.value)
            assertEquals(1, sent.size)
        }
    }

    @Test fun visibleIdleViewerRequestsOneFreshCatalogAfterASequenceOfRoleChanges() = runBlocking {
        val idle = AtomicBoolean(false)
        val sent = CopyOnWriteArrayList<String>()
        val manager = RTBuddyManager({ sent.add(it.rawPacket.toHexString()) }, { error("unexpected raw send") },
            { true }, { 9 }, { _, _ -> }, {}, {}, {}, stemAllowed = { true }, stemIdle = { idle.get() })
        manager.use {
            assertTrue(manager.requestDescriptors())
            manager.feed(wx(1, descriptor(22, "drvcomm", driver), descriptor(27, "neorelay", relay)))
            val watch = launch { manager.observeStemTelemetry().collect {} }
            try {
                repeat(3) { manager.stemPrimarySettled(changed = true) }
                delay(800)
                assertEquals(1, sent.size)
                idle.set(true)
                withTimeout(3_000) { while (sent.size < 2) delay(50) }
                delay(400)
                assertEquals(listOf("04000400170000001000040008012200", "04000400170000001000040008022200"), sent)
                manager.feed(wx(6, descriptor(22, "drvcomm", driver), descriptor(27, "neorelay", relay)))
                val result = manager.observeStemTelemetry().first()
                assertEquals(3L, result.primaryGeneration)
                assertEquals(StemDiscovery.READY, result.discovery)
            } finally { watch.cancel() }
        }
    }

    @Test fun normalCatalogRequiresSameIdentityAndDoesNotChangeTheInputFormat() {
        fun announcePair(type: Int, valid: Boolean = true) {
            val data = SensorDataWX.newBuilder().setSeq(1).setLogType(type)
                .addSensorDescriptor(descriptor(4, "drvcomm", driver))
                .addSensorDescriptor(descriptor(8, "neorelay", if (valid) relay else driver)).build()
            reader.receive(data, byteArrayOf(), 0, false)
        }
        announcePair(1, valid = false)
        assertNull(reader.binding)
        announcePair(1)
        assertEquals(StemTelemetry(location = 2, serviceCount = 2, catalogType = 1,
            providerGeneration = 1L, services = boundServices(4, 8)), reader.snapshot(0))
        reader.subscribe()
        receive(input(8, force))
        assertEquals(1L, reader.snapshot(100L).count)
        assertEquals(1, reader.snapshot(100L).catalogType)
        announcePair(7)
        assertNull(reader.binding)
        assertEquals(StemTelemetry(discovery = StemDiscovery.UNSUPPORTED, catalogType = 7), reader.snapshot(100))
        announcePair(3)
        receive(byteArrayOf(50, 2, 8, 8))
        assertEquals(StemDiscovery.REMOVED, reader.snapshot(100).discovery)
        assertTrue(reader.snapshot(100).services.isEmpty())
        assertNull(reader.binding)
    }

    @Test fun splitDynamicCatalogRequiresExactServiceIdentityAndMatchingLocation() {
        announce(2, descriptor(22, "drvcomm", driver))
        for (invalid in listOf(
            descriptor(27, "neorelay", relay, location = 1),
            descriptor(27, "neorelay", relay, location = 0x100000002L),
            descriptor(27, "neorelay", relay, vendor = 0),
            descriptor(27, "neo", relay),
            descriptor(27, "neorelay", relay.copyOf(relay.size - 1)),
            descriptor(27, "neorelay", relay.clone().apply { this[42] = 0x7f })
        )) {
            announce(3, invalid)
            assertNull(reader.binding)
        }
        announce(4, descriptor(27, "neorelay", relay))
        val first = requireNotNull(reader.binding)
        announce(5, descriptor(25, "unknown", driver))
        assertSame(first, reader.binding)
        announce(6, descriptor(27, "neorelay", relay))
        assertNotEquals(first, reader.binding)
        announce(7, descriptor(29, "neorelay", relay))
        assertNull(reader.binding)
    }

    @Test fun replacementRemovalRestartAndDuplicateAddressesInvalidate() {
        reader.subscribe()
        bind()
        receive(input(27, force))
        announce(8, descriptor(22, "changed", driver))
        assertEquals(StemTelemetry(serviceCount = 2, discovery = StemDiscovery.PARTIAL, catalogType = 3,
            services = listOf(StemService(22, null), StemService(27, "neorelay", 2))), reader.snapshot(100L))
        bind()
        receive(byteArrayOf(50, 2, 8, 22)) // Field 6 without a verified removal grammar
        assertNull(reader.binding)
        bind()
        announce(1, descriptor(27, "neorelay", relay))
        assertNull(reader.binding)
        announce(3, descriptor(22, "drvcomm", driver), descriptor(22, "drvcomm", driver))
        assertNull(reader.binding)
    }

    @Test fun batchedNativeAndRelayPacketsContributeOnceWithSignedFieldsAndPlotBreaks() {
        bind()
        reader.subscribe()
        val trajectory = ByteArray(94).apply { this[0] = 0xd4.toByte(); this[51] = 0x40; this[52] = 0xff.toByte() }
        val mixed = ByteArray(70).apply {
            this[0] = 0xd6.toByte()
            this[33] = 0x02
            this[34] = 0x80.toByte()
            this[51] = 0x03
        }
        receive(input(26, force.clone().apply { this[0] = 2 }) + input(27, force) +
            input(26, compact.clone().apply { this[0] = 5 }) + input(27, compact) +
            input(27, trajectory) + input(27, mixed))
        val result = reader.snapshot(100L)
        assertEquals(2, result.location)
        assertEquals(4L, result.count)
        assertEquals(listOf(-3), result.force)
        assertEquals(listOf(2, Int.MIN_VALUE, -32766), result.touch)
        assertEquals(listOf(Int.MIN_VALUE, -192, Int.MIN_VALUE), result.trajectory)
        assertTrue(result.live)
        assertFalse(reader.snapshot(1_100L).live)
    }

    @Test fun optInExactLengthsAndBoundedLifetime() {
        bind()
        receive(input(27, force))
        reader.subscribe()
        receive(input(27, force), allowed = false)
        receive(input(27, force.copyOf(27)) + input(27, compact.copyOf(36)) + input(9, force))
        receive(byteArrayOf(90, 32, 8, 27, 26, 28) + force) // GET, not a sensor input
        assertEquals(0L, reader.snapshot(100L).count)
        repeat(130) { receive(input(27, force.clone().apply { this[12] = it.toByte() })) }
        assertEquals(130L, reader.snapshot(100L).count)
        assertEquals(120, reader.snapshot(100L).force.size)
        assertEquals(-246, reader.snapshot(100L).force.first())
        reader.subscribe()
        reader.unsubscribe()
        assertTrue(reader.snapshot(100L).live)
        reader.unsubscribe()
        assertEquals(StemTelemetry(location = 2, serviceCount = 2, catalogType = 3,
            providerGeneration = 1L, services = boundServices(22, 27)), reader.snapshot(100L))
    }
}
