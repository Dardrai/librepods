/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.ByteString
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RTBuddyPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.types.SensorDataWxBuddyPayload
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorCommand
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDescriptor
import org.junit.Assert.*
import org.junit.Test

class HostLibMeterTest {
    // The 9B47 descriptor dictionary only. Bind it at a different address from the capture.
    private val dictionary = ("d3000000050000810d0000094d61785265706f727453697a650100004000000446000000000000001000000941636365" +
        "73736f7279536572766963650a000009486f73744c69624849440200180000094d756c7469706c65496e746572666163" +
        "65456e61626c65640100000b0800000956656e646f72494440000004ac05000000000000100000095265706f72744465" +
        "7363726970746f723901008a0635ff0901a101c00600ff091aa101c00635ff0902a101850105200a0e031427ffffff7f" +
        "75209501b1020600ff0923a10015002485010635ff090295457508810285020903950175088102c0c00635ff0904a101" +
        "850205200a0e03150027ffffff7f75209501b1020600ff0923a10015002485030635ff09049502750881028504090395" +
        "0175088102c0c00635ff0906a101850305200a0e03150027ffffff7f75209501b1020600ff0923a10015002485050635" +
        "ff090695027508810285060907950175088102c0c00635ff0908a101850405200a0e03150027ffffff7f750895efb102" +
        "0600ff0923a10015002485070635ff090895ef750881028508090995ef75088102c0c00635ff0908a10185050635ff09" +
        "081500250175089501b1020600ff0923a1001500250185090635ff0908950275088102c0c0010000").hexToByteArray()
    private fun catalog(id: Int = 31) = SensorDataWX.newBuilder().setSeq(1).setLogType(3)
        .addSensorDescriptor(SensorDescriptor.newBuilder().setServiceValue(id)
            .setSensorDescriptor(ByteString.copyFrom(dictionary))).build()
    private fun packet(body: ByteArray) =
        byteArrayOf(4, 0, 4, 0, 0x17, 0, 0, 0, 16, 0, body.size.toByte(), (body.size ushr 8).toByte()) + body
    private fun sample() = ByteArray(70).apply { this[0] = 1; this[1] = 0x1b }
    private fun command(id: Int, bytes: ByteArray) = SensorDataWX.newBuilder().setCommand(
        SensorCommand.newBuilder().setServiceValue(id).setPayload(ByteString.copyFrom(bytes))).build().toByteArray()

    @Test fun exactDescriptorAndDynamicAddressRequired() {
        val host = HostLibMeter()
        val entry = SensorDescriptorLayout.service(dictionary)!!
        host.announce(31, entry)
        val provider = host.provider!!
        assertEquals("420b081f10021a0501c8000000", provider.timer(true).toHexString())
        assertEquals("420b081f10021a050100000000", provider.timer(false).toHexString())
        host.announce(32, entry)
        assertNull(host.provider)
        host.retire()
        host.announce(31, entry)
        assertNotSame(provider, host.provider)
        entry.hid!![10] = 0
        host.announce(31, entry)
        assertNull(host.provider)
    }

    @Test fun ignoresOtherProvidersCountsEachBankAndSeparatesStaleOrLateReports() {
        val stems = StemReports()
        stems.receive(catalog(), byteArrayOf(), 1, false)
        val run = HostLibMeter.Window(stems.host.provider!!)
        stems.host.run = run
        fun incoming(bytes: ByteArray, time: Long) {
            val body = byteArrayOf(16, 3) + bytes
            stems.receive(SensorDataWX.parseFrom(body), packet(body).drop(6).toByteArray(), time, false)
        }
        val s = sample()
        incoming(command(8, s), 10)
        assertEquals(0, run.passive)
        run.started = true
        incoming(byteArrayOf(74, 2, 8, 31), 12)
        incoming(command(31, s) + command(31, s.copyOf().apply { this[36] = 2 }), 20)
        s[36] = 2
        s[37] = 3
        incoming(SensorDataWX.newBuilder().addAnotherSensorStream(
            ByteString.copyFrom(byteArrayOf(31, 0) + s)).build().toByteArray(), 220)
        incoming(command(31, s.apply { this[66] = -1; this[67] = -1 }), 420)
        incoming(command(31, ByteArray(70) { -1 }.apply { this[0] = 1; this[1] = -3 }), 620)
        incoming(command(31, byteArrayOf(2, 5)), 625)
        incoming(command(31, ByteArray(69)), 626)
        run.stopping = true
        incoming(byteArrayOf(74, 2, 8, 31), 800)
        incoming(command(31, sample()), 820)
        val result = run.summary()
        assertTrue(result, "SET status 0/0" in result)
        assertTrue(result, "3 candidates in 200 ms · changes A 1 / B 1" in result)
        assertTrue(result, "1 stale markers · 3 other · 1 after stop · HID status 5" in result)
        assertTrue(result, "Code ranges A 0 0 0 0 0 0 0 512" in result)
        assertTrue(result, "Code ranges B 3 0 0 0 0 0 0 0" in result)
        stems.receive(catalog(), byteArrayOf(), 840, false)
        incoming(command(31, sample()), 1010)
        assertEquals(result, run.summary())
    }

    @Test fun rejectedWearStatusIsNotAnAcousticReading() {
        val run = HostLibMeter.Window(HostLibMeter.Provider(19))
        run.started = true
        run.input(byteArrayOf(2, 2), 0, 2, 100)
        assertTrue("0 candidates" in run.summary())
        assertTrue("did not detect in-ear wear" in run.summary())
        assertFalse("Code ranges" in run.summary())
    }

    @Test fun firmwareGeneratedInputSurvivesFramingInBothKnownWxContainers() {
        // 9B47 timer callback in the offline replay, synthetic floats 10.25 to 25.25.
        // The two WX containers are test fixtures, not a capture of this input on the wire.
        val report = ("011b41ffff2d1600b81900000000ffff00ffffff100a800b800c800d800e800f8010801180" +
            "12801380148015801680178018801980134b000000ffff0000320000238b6a0000").hexToByteArray()
        val stems = StemReports()
        stems.receive(catalog(19), byteArrayOf(), 1, false)
        val run = HostLibMeter.Window(stems.host.provider!!)
        stems.host.run = run
        run.started = true
        val flat = packet(byteArrayOf(8, 2, 16, 3) + command(19, report))
        val packed = packet(SensorDataWX.newBuilder().setSeq(3).setLogType(1)
            .addAnotherSensorStream(ByteString.copyFrom(byteArrayOf(19, 0) + report)).build().toByteArray())
        val frames = SensorFrames()
        var at = 0L
        for (byte in flat + packed) for (frame in frames.feed(byteArrayOf(byte))) {
            val parsed = RTBuddyPacket.parse(frame)
            stems.receive((parsed.rtBuddyPayload as SensorDataWxBuddyPayload).data, parsed.payload, at, false)
            at += 200
        }
        assertTrue(run.summary(), "2 candidates in 200 ms · changes A 0 / B 0" in run.summary())
    }

    @Test fun replayAllFirmwareHeaderVariantsWithoutRelaxingSharedParser() {
        val stems = StemReports()
        stems.receive(catalog(19), byteArrayOf(), 1, false)
        val run = HostLibMeter.Window(stems.host.provider!!)
        stems.host.run = run
        val bytes = ByteArray(70) { (it + 1).toByte() }.apply { this[1] = 0x1b }
        fun single(type: Int, id: Int = 19, data: ByteArray = bytes, tail: ByteArray = byteArrayOf()) =
            packet(byteArrayOf(8, 1) + (if (type == 0) byteArrayOf() else byteArrayOf(16, type.toByte())) +
                command(id, data) + tail)
        fun feed(frame: ByteArray) {
            val parsed = try { RTBuddyPacket.parse(frame) } catch (_: Exception) {
                stems.host.inspectRejectedFrame(frame, 0)
                return
            }
            val decoded = parsed.rtBuddyPayload as? SensorDataWxBuddyPayload ?: return
            stems.receive(decoded.data, parsed.payload, 0, false)
        }
        val fifth = single(5)
        assertThrows(IllegalArgumentException::class.java) { RTBuddyPacket.parse(fifth) }
        feed(fifth)
        assertEquals(1, run.passive)
        run.started = true
        for (i in 0..7) feed(single(i))
        run.noteFrame(22, false)
        run.noteFrame(92, true)
        run.stopping = true
        run.noteFrame(22, false)
        run.stopping = false
        val summary = run.summary()
        assertTrue(summary, "WX frames 2 · large 1 · rejected 1 · types 0xdf" in summary)
        // The rejected-frame count includes the passive check before the eight active frames.
        assertTrue(summary, "8 candidates" in summary && "2 outside normal parser" in summary)
        // A synthesized variable two-byte trailer like the motion transport's.
        // A single tag, a second provider or a mismatched report must never count.
        feed(single(7, tail = byteArrayOf(0x23, 0)))
        assertTrue(run.summary(), "9 candidates" in run.summary())
        val result = run.summary()
        feed(single(5, 8))
        feed(single(5, data = ByteArray(70)))
        feed(single(5, data = ByteArray(69)))
        feed(single(5, tail = byteArrayOf(0)))
        feed(single(3, tail = byteArrayOf(0, 0)))
        stems.host.inspectRejectedFrame(fifth.copyOf().apply { this[8] = 0 }, 0)
        stems.receive(catalog(19), byteArrayOf(), 2, false)
        feed(fifth)
        assertEquals(result, run.summary())
    }

    private fun collecting() = HostLibMeter.Window(HostLibMeter.Provider(31), collect = true)
        .apply { started = true }

    @Test fun extraCodesStayUnsignedAndSeparateFromTheTwoBanks() {
        val run = collecting()
        val s = sample()
        val codes = listOf(47, 21, 54, 253, 64, 130)
        s[60] = 38
        s[61] = -1
        listOf(5, 6, 2, 65, 8, 9).forEachIndexed { i, k -> s[k] = codes[i].toByte() }
        run.input(s, 0, s.size, 159)
        s.fill(0)
        val reading = run.drain()!!.single()
        assertEquals(codes, reading.extra.toList())
        assertEquals(38, reading.history60)
        assertEquals(255, reading.history61)
        assertEquals(List(16) { -32768 }, reading.codes.toList())
    }

    @Test fun fastQueueAcceptsOnlyAnEntireMatchingBatchAndRequiresDistinctArrivals() {
        val stems = StemReports()
        stems.receive(catalog(), byteArrayOf(), 1, false)
        val run = HostLibMeter.Window(stems.host.provider!!, collect = true, source = MeterSource.FAST)
        stems.host.run = run
        fun item(x: Int, id: Int = 31, flags: Int = 1) = command(id,byteArrayOf(3,x.toByte(),flags.toByte()))
        fun batch(body: ByteArray, time: Long) =
            stems.host.inspectRejectedFrame(packet(byteArrayOf(8, 1, 16, 7) + body + byteArrayOf(11, 0)), time)
        batch(item(41),80)
        assertEquals(1,run.passive)
        run.started = true
        run.ack()
        batch(item(1) + item(2, 30),90)
        batch(item(1) + item(2, flags = 4),90)
        batch(item(1) + item(2) + item(3) + item(4),90)
        assertTrue(run.drain()!!.isEmpty())
        batch(item(43) + item(44) + item(255,flags = 3),100)
        val saved = run.drain()!!
        assertEquals(listOf(43,44,255),saved.map { it.extra[0] })
        assertEquals(3,saved.last().extra[1])
        assertTrue(saved.all { it.atMs == 100L && it.codes.isEmpty() })
        assertFalse(run.healthy(100))
        val packed = SensorDataWX.newBuilder().addAnotherSensorStream(
            ByteString.copyFrom(byteArrayOf(31,0,3,7,0))).build()
        stems.receive(packed, byteArrayOf(), 150, false)
        assertTrue(run.healthy(450))
        assertFalse(run.healthy(451))
        assertEquals(7,run.drain()!!.single().extra[0])
        run.input(byteArrayOf(4,2),0,2,170)
        assertFalse(run.healthy(170))
        assertTrue("HID status 2" in run.summary())
    }

    @Test fun fastPlaybackTypeFiveTailIsRecoveredOnlyForTheCurrentMeter() {
        // Header type and trailer length from the Pixel playback check. Numeric payload is synthetic.
        val stems = StemReports()
        stems.receive(catalog(), byteArrayOf(), 1, false)
        val run = HostLibMeter.Window(stems.host.provider!!, collect = true, source = MeterSource.FAST)
        stems.host.run = run
        run.started = true
        fun frame(id: Int) = packet(byteArrayOf(8, 41, 16, 5) +
            command(id,byteArrayOf(3,37,0)) + byteArrayOf(0x55,0))
        val sample = frame(31)
        assertThrows(com.google.protobuf.InvalidProtocolBufferException::class.java) { RTBuddyPacket.parse(sample) }
        stems.host.inspectRejectedFrame(frame(30), 200)
        stems.host.inspectRejectedFrame(sample, 250)
        stems.host.retire()
        stems.host.inspectRejectedFrame(sample, 300)
        val saved = run.drain()!!.single()
        assertEquals(250L,saved.atMs)
        assertEquals(listOf(37,0),saved.extra.toList())
        assertTrue("Recovered types 0x20 · two-byte tails 1" in run.summary())
    }

    @Test fun roomRemainsIdleAndFastTimerCannotFollowAnUnconfirmedStop() = runBlocking {
        val sent = mutableListOf<String>()
        var idle = true
        val start = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<MeterFeed>()
        manager(idle = {idle}, playback = {true}) { sent += it.toHexString(); start.complete(Unit); true }.use { link ->
            val trial = launch {
                link.checkHostMeter(compare = { ready.complete(it); awaitCancellation() },
                    source = MeterSource.FAST, room = true) { true }
            }
            withTimeout(3_000) { start.await() }
            val input = packet(byteArrayOf(16, 3) + command(31,byteArrayOf(3,43,1)))
            link.feed(packet(byteArrayOf(16,3,74,2,8,31)) + input)
            delay(20)
            link.feed(input)
            val feed = withTimeout(2_000) { ready.await() }
            idle = false
            assertNull(feed.drain())
            trial.cancelAndJoin()
            idle = true
            assertTrue(link.checkHostMeter { true }.contains("Busy"))
            assertEquals(listOf("420b081f10021a050232000000","420b081f10021a050200000000"),sent)
        }
    }

    private fun HostLibMeter.Window.ack(id: Int = 31, status: Int = 0) {
        val body = byteArrayOf(16, 3, 74, 4, 8, id.toByte(), 16, status.toByte())
        receive(SensorDataWX.parseFrom(body), packet(body).drop(6).toByteArray(), 0)
    }

    @Test fun comparisonRequiresTheMatchingSetReplyAndTwoDistinctFreshArrivalTimes() {
        val window = collecting()
        window.input(sample(), 0, 70, 100)
        window.input(sample(), 0, 70, 300)
        assertFalse(window.healthy(300))
        window.ack(id = 30)
        assertFalse(window.healthy(300))
        window.ack(status = 1)
        assertFalse(window.healthy(300))

        val live = collecting()
        live.ack()
        assertFalse(live.healthy(100))
        live.input(sample(), 0, 70, 100)
        assertFalse(live.healthy(100))
        live.input(sample(), 0, 70, 100)
        assertFalse(live.healthy(100))
        live.input(sample(), 0, 70, 300)
        assertFalse(live.healthy(299))
        assertTrue(live.healthy(300))
        assertTrue(live.healthy(1_500))
        assertFalse(live.healthy(1_501))
        live.stopping = true
        assertFalse(live.healthy(300))
    }

    @Test fun staleMarkerOrStatusEndsCollectionEligibilityEvenAfterFreshInputResumes() {
        val stale = sample().apply { this[66] = -1; this[67] = -1 }
        for (invalid in listOf(stale, byteArrayOf(2, 2), sample().copyOf(69))) {
            val window = collecting()
            window.ack()
            window.input(sample(), 0, 70, 100)
            window.input(sample(), 0, 70, 300)
            assertTrue(window.healthy(300))
            window.drain()
            window.input(invalid, 0, invalid.size, 500)
            assertFalse(window.healthy(500))
            assertTrue(window.drain()!!.isEmpty())
            window.input(sample(), 0, 70, 700)
            assertFalse(window.healthy(700))
        }
    }

    @Test fun onlyComparisonBuffersReadingsAndOverflowCannotBeClearedByDraining() {
        val silent = HostLibMeter.Window(HostLibMeter.Provider(31)).apply { started = true }
        silent.input(sample(), 0, 70, 100)
        assertNull(silent.drain())
        val window = collecting()
        window.ack()
        val bytes = sample()
        repeat(32) {
            bytes[21] = it.toByte()
            window.input(bytes, 0, 70, 100L + it)
        }
        assertTrue(window.healthy(131))
        val first = window.drain()!!
        assertEquals((100L..131L).toList(), first.map { it.atMs })
        assertEquals(List(32) { it - 32768 }, first.map { it.codes[0] })
        assertTrue(window.drain()!!.isEmpty())
        repeat(32) { window.input(bytes, 0, 70, 200L + it) }
        assertTrue(window.healthy(231))
        window.input(bytes, 0, 70, 232)
        assertFalse(window.healthy(232))
        assertEquals((200L..231L).toList(), window.drain()!!.map { it.atMs })
        assertFalse(window.healthy(232))
    }

    private fun manager(idle: () -> Boolean = { true }, playback: () -> Boolean = { false },
                        send: (ByteArray) -> Boolean) = RTBuddyManager({ false }, { false }, { true },
        { 9 }, { _, _ -> }, {}, {}, {}, stemAllowed = { true }, stemIdle = idle,
        stemProbeAllowed = idle, meterPlaybackAllowed = playback,
        stemWrite = { bytes, permit -> permit() && send(bytes.copyOfRange(14, bytes.size)) })
        .also { it.feed(packet(catalog().toByteArray())) }

    @Test fun rejectedMeasurementsReachOnlyTheActiveMeterAndExcludeLateInput() = runBlocking {
        // The Pixel saved counts, not the failed envelopes. Three distinct synthetic
        // layouts reproduce those same counts through the socket framer and manager.
        val ack = packet(byteArrayOf(16, 3, 74, 2, 8, 31))
        val ranges = intArrayOf(5, 7, 4, 2, 2, 4, 4, 4)
        val layouts = listOf(5 to byteArrayOf(), 7 to byteArrayOf(0x23, 0), 3 to byteArrayOf())
        layouts.map { (type, tail) -> async {
            val start = CompletableDeferred<Unit>()
            val stop = CompletableDeferred<Unit>()
            fun measurement(seq: Int, high: Boolean): ByteArray {
                val data = sample()
                if (high) ranges.forEachIndexed { i, v -> data[21 + 2 * i] = v.toByte() }
                // In the third case the apparent trailer belongs to the report itself.
                if (type == 3) { data[68] = -1; data[69] = -1 }
                return packet(byteArrayOf(8, seq.toByte(), 16, type.toByte()) + command(31, data) + tail)
            }
            manager { if (start.isCompleted) stop.complete(Unit) else start.complete(Unit) }.use { link ->
                var active = true
                val check = async { link.checkHostMeter { active } }
                withTimeout(3_000) { start.await() }
                link.feed(ack)
                repeat(11) { link.feed(measurement(it, it % 2 == 1)) }
                active = false
                withTimeout(3_000) { stop.await() }
                link.feed(measurement(11, true) + ack)
                val result = check.await()
                assertTrue(result, "SET status 0/0" in result && "11 candidates" in result)
                assertTrue(result, "changes A 10 / B 0" in result && "1 after stop" in result)
                assertTrue(result, "12 outside normal parser" in result)
                assertTrue(result, "WX frames 12 · large 11 · rejected 11 · types 0x8" in result)
                val mask = (1 shl type).toString(16)
                val tails = if (tail.isEmpty()) 0 else 12
                val endings = if (type == 3) 12 else 0
                assertTrue(result, "Recovered types 0x$mask · two-byte tails $tails · FF FF endings $endings" in result)
                assertTrue(result, "Code ranges A 5 7 4 2 2 4 4 4" in result)
            }
        } }.awaitAll()
        Unit
    }

    private enum class Exit { CANCEL, PLAYBACK_LOST, OWNER_LOST, PROVIDER_REPLACED, PRIMARY_RETIRED }

    @Test fun comparisonDrainsOnlyNewSamplesAndStopsOnlyOnTheOriginalProvider() = runBlocking {
        val ack = packet(byteArrayOf(16, 3, 74, 2, 8, 31))
        fun input(data: ByteArray) = packet(byteArrayOf(16, 5) + command(31, data))
        Exit.entries.map { exit -> async {
            var playing = false
            var permitted = true
            var owner = true
            val sent = mutableListOf<String>()
            val start = CompletableDeferred<Unit>()
            val comparing = CompletableDeferred<MeterFeed>()
            manager(idle = { !playing }, playback = { permitted }) {
                sent += it.toHexString()
                start.complete(Unit)
                true
            }.use { link ->
                val job = launch {
                    link.checkHostMeter(compare = { feed ->
                        comparing.complete(feed)
                        awaitCancellation()
                    }) { owner }
                }
                withTimeout(3_000) { start.await() }
                link.feed(ack + input(sample()))
                delay(10) // Separate the two arrival times on the manager's monotonic clock.
                link.feed(input(sample()))
                val feed = withTimeout(2_000) { comparing.await() }
                playing = true
                assertTrue(feed.drain()!!.isEmpty()) // The idle baseline was consumed before entry.
                link.feed(input(sample().apply { this[21] = 42; this[22] = -128; this[52] = -1 }))
                val reading = feed.drain()!!.single()
                assertEquals(16, reading.codes.size)
                assertEquals(42, reading.codes.first())
                assertEquals(32512, reading.codes.last())
                assertTrue(feed.drain()!!.isEmpty())
                when (exit) {
                    Exit.CANCEL -> Unit
                    Exit.PLAYBACK_LOST -> permitted = false
                    Exit.OWNER_LOST -> owner = false
                    Exit.PROVIDER_REPLACED -> link.feed(packet(catalog().toByteArray()))
                    Exit.PRIMARY_RETIRED -> link.retireStemProvider()
                }
                if (exit != Exit.CANCEL) assertNull(feed.drain())
                job.cancelAndJoin()
                assertNull(feed.drain())
            }
            val expected = mutableListOf("420b081f10021a0501c8000000")
            if (exit != Exit.PROVIDER_REPLACED && exit != Exit.PRIMARY_RETIRED)
                expected += "420b081f10021a050100000000"
            assertEquals(exit.name, expected, sent)
        } }.awaitAll()
        Unit
    }

    @Test fun playbackComparisonOnlyConfirmsCleanupForAnAcknowledgedStop() = runBlocking {
        val ack = packet(byteArrayOf(16, 3, 74, 2, 8, 31))
        val input = packet(byteArrayOf(16, 5) + command(31, sample()))
        listOf(true, false).map { reply -> async {
            val start = CompletableDeferred<Unit>()
            val stop = CompletableDeferred<Unit>()
            var measured = false
            var confirmed = false
            manager(playback = { true }) {
                if (start.isCompleted) stop.complete(Unit) else start.complete(Unit)
            }.use { link ->
                val job = async {
                    link.checkHostMeter(compare = { measured = true }, modePlayback = true,
                        onConfirmedStop = { confirmed = true }) { true }
                }
                withTimeout(3_000) { start.await() }
                link.feed(ack + input)
                delay(10)
                link.feed(input)
                withTimeout(3_000) { stop.await() }
                assertTrue(measured)
                assertFalse(confirmed)
                if (reply) link.feed(ack)
                job.await()
                assertEquals(reply, confirmed)
                assertTrue(link.observeSplNoise().first().playbackCheckSpent)
            }
        } }.awaitAll()
        Unit
    }

    @Test fun blindTimerConsumptionIsVisibleEvenIfNoFeedArrives() = runBlocking {
        val start = CompletableDeferred<Unit>()
        manager(playback = { true }) { start.complete(Unit); true }.use { link ->
            assertFalse(link.observeSplNoise().first().playbackCheckSpent)
            assertTrue(link.checkHostMeter(compare = { fail() }, modePlayback = true) { false }.contains("Busy"))
            assertFalse(link.observeSplNoise().first().playbackCheckSpent)
            val check = launch { link.checkHostMeter(compare = { fail() }, modePlayback = true) { true } }
            withTimeout(3_000) { start.await() }
            check.cancelAndJoin()
            assertTrue(link.observeSplNoise().first().playbackCheckSpent)
        }
        manager { fail("Unexpected write"); false }.use { link ->
            assertFalse(link.observeSplNoise().first().playbackCheckSpent)
        }
    }

    @Test fun playbackPermissionDoesNotBypassTheInitialIdleRequirement() = runBlocking {
        manager(idle = { false }, playback = { true }) { error("Unexpected timer write") }.use { link ->
            assertTrue(link.checkHostMeter(compare = { fail("Unexpected playback") }) { true }.contains("Busy"))
            assertTrue(link.checkHostMeter { true }.contains("Busy"))
        }
    }

    @Test fun missingSetReplyTimesOutWithoutPlaybackAndStillSendsOneStop() = runBlocking {
        val start = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        manager(playback = { true }) {
            sent += it.toHexString()
            if (start.isCompleted) stop.complete(Unit) else start.complete(Unit)
        }.use { link ->
            val job = launch {
                link.checkHostMeter(compare = { fail("No SET reply") }) { true }
            }
            withTimeout(3_000) { start.await() }
            val input = packet(byteArrayOf(16, 3) + command(31, sample()))
            link.feed(input)
            delay(10)
            link.feed(input)
            withTimeout(6_000) { stop.await() }
            job.cancelAndJoin() // Skip the trailing reply wait after witnessing Stop.
        }
        assertEquals(listOf("420b081f10021a0501c8000000", "420b081f10021a050100000000"), sent)
    }

    @Test fun cancellingWhileActiveSendsExactlyOneStopAndCannotRestart() = runBlocking {
        val start = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        manager { sent += it.toHexString(); start.complete(Unit); true }.use { link ->
            val job = launch { link.checkHostMeter { true } }
            withTimeout(3_000) { start.await() }
            job.cancelAndJoin()
            assertTrue(link.checkHostMeter { true }.contains("already checked"))
        }
        assertEquals(listOf("420b081f10021a0501c8000000", "420b081f10021a050100000000"), sent)
    }

    @Test fun noWritesIfAlreadyStreamingOrProviderRetiredBeforeStart() = runBlocking {
        var sent = 0
        manager { sent++; true }.use { link ->
            val check = async(start = CoroutineStart.UNDISPATCHED) { link.checkHostMeter { true } }
            link.feed(packet(byteArrayOf(16, 3) + command(31, sample())))
            assertTrue(check.await().contains("already running"))
            val second = async(start = CoroutineStart.UNDISPATCHED) { link.checkHostMeter { true } }
            link.feed(packet(catalog(20).toByteArray()))
            assertTrue(second.await().contains("Route changed"))
        }
        assertEquals(0, sent)
    }
}
