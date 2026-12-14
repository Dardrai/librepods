package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.ByteString
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RTBuddyPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorCommand
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.types.SensorDataWxBuddyPayload
import me.kavishdevar.librepods.core.data.apple.BuddyState
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SensorTransportTest {
    @Test fun motionOwnersShareOneStreamAndReleaseOnlyTheirOwnRequest() {
        val writes = mutableListOf<AACPPacket>()
        val states = mutableListOf<BuddyState>()
        val manager = RTBuddyManager({ writes += it; true }, { true }, { true }, { 9 }, { _, _ -> }, {}, { states += it }, {})
        // Equal values still represent two independent clients.
        data class Owner(val name: String)
        val screen = Owner("motion")
        val spatial = Owner("motion")
        try {
            assertTrue(writes.isEmpty())
            assertTrue(manager.setHeadTrackingEnabled(true, screen))
            assertTrue(manager.setHeadTrackingEnabled(true, spatial))
            assertEquals(1, writes.size)
            manager.setHeadTrackingEnabled(false) // Legacy Stop has no claim on either owner.
            manager.setHeadTrackingEnabled(false, screen)
            assertEquals(1, writes.size)
            assertEquals(listOf(BuddyState.WAITING), states)
            manager.setHeadTrackingEnabled(false, spatial)
            assertEquals(2, writes.size)
            assertEquals(BuddyState.INACTIVE, states.last())
            manager.setHeadTrackingEnabled(false, spatial)
            assertEquals(2, writes.size)
        } finally { manager.close() }
    }

    @Test fun controlRefreshResumesOnlyOwnersStillPresentWhenTheReplacementStarts() {
        val owners = MotionOwners()
        val released = Any()
        val live = Any()
        val original = RTBuddyManager({ true }, { true }, { true }, { 9 }, { _, _ -> }, {}, {}, {}, sharedMotionOwners = owners)
        original.setHeadTrackingEnabled(true, released)
        original.setHeadTrackingEnabled(true, live)
        original.close()
        owners.set(released, false) // AACP accepts release during the manager-free refresh gap.
        val writes = mutableListOf<AACPPacket>()
        val replacement = RTBuddyManager({ writes += it; true }, { true }, { true }, { 9 }, { _, _ -> }, {}, {}, {}, sharedMotionOwners = owners)
        try {
            replacement.reconcileHeadTracking()
            assertEquals(1, writes.size)
            replacement.setHeadTrackingEnabled(false, released)
            assertEquals(1, writes.size)
            replacement.setHeadTrackingEnabled(false, live)
            assertEquals(2, writes.size)
            assertFalse(owners.wanted())
        } finally { replacement.close() }
    }

    @Test fun releasingTheLastOwnerDuringControlRefreshCannotRestartOnTheReplacement() {
        val owners = MotionOwners()
        val owner = Any()
        val original = RTBuddyManager({ true }, { true }, { true }, { 9 }, { _, _ -> }, {}, {}, {}, sharedMotionOwners = owners)
        original.setHeadTrackingEnabled(true, owner)
        original.close()
        owners.set(owner, false)
        val writes = mutableListOf<AACPPacket>()
        val replacement = RTBuddyManager({ writes += it; true }, { true }, { true }, { 9 }, { _, _ -> }, {}, {}, {}, sharedMotionOwners = owners)
        try {
            replacement.reconcileHeadTracking()
            replacement.setSuspended(true)
            replacement.setSuspended(false)
            assertTrue(writes.isEmpty())
        } finally { replacement.close() }
    }

    @Test fun caseRetirementClearsEveryOwnerAndMicrophoneResumeDoesNotReplayThem() {
        val writes = mutableListOf<AACPPacket>()
        val manager = RTBuddyManager({ writes += it; true }, { true }, { true }, { 9 }, { _, _ -> }, {}, {}, {})
        try {
            manager.setHeadTrackingEnabled(true, Any())
            manager.setHeadTrackingEnabled(true, Any())
            manager.stopAllHeadTracking()
            assertEquals(2, writes.size)
            manager.setSuspended(true)
            manager.setSuspended(false)
            manager.reconcileHeadTracking()
            assertEquals(2, writes.size)
        } finally { manager.close() }
    }

    @Test fun requestedIntervalsUpdateTheLiveStreamWithoutRaisingLegacyRate() {
        val writes = mutableListOf<AACPPacket>()
        val manager = RTBuddyManager({ writes += it; true }, { true }, { true }, { 9 }, { _, _ -> }, {}, {}, {})
        try {
            assertFalse(manager.setMotionInterval(kotlin.time.Duration.parse("5ms")))
            manager.setHeadTrackingEnabled(true)
            assertTrue(manager.setMotionInterval(kotlin.time.Duration.parse("20ms")))
            val packet = (writes.last() as RTBuddyPacket).rtBuddyPayload as SensorDataWxBuddyPayload
            val config = packet.data.serviceSettings.configuration.toByteArray()
            assertArrayEquals(byteArrayOf(1, 0x40, 0x9c.toByte(), 0, 0), config) // 40,000 us legacy floor.
            assertTrue(manager.setMotionInterval(kotlin.time.Duration.parse("80ms")))
            val slower = ((writes.last() as RTBuddyPacket).rtBuddyPayload as SensorDataWxBuddyPayload)
                .data.serviceSettings.configuration.toByteArray()
            assertArrayEquals(byteArrayOf(1, 0x80.toByte(), 0x38, 1, 0), slower)
            manager.setHeadTrackingEnabled(false)
        } finally { manager.close() }
    }
    private fun frame(log: Int = 3) = RTBuddyPacket.create(SensorDataWxBuddyPayload(
        SensorDataWX.newBuilder().setSeq(7).setLogType(log)
            .addAnotherSensorStream(ByteString.copyFrom(ByteArray(58))).build())).rawPacket

    @Test fun framesSurviveEveryReadBoundaryAndAdjacentRecordsWithoutAcceptingOversizedLengths() {
        val record = frame()
        for (split in 1 until record.size) {
            val parser = SensorFrames()
            assertTrue(parser.feed(record.copyOfRange(0, split)).isEmpty())
            assertArrayEquals(record, parser.feed(record.copyOfRange(split, record.size)).single())
        }
        val parser = SensorFrames()
        val oversized = record.copyOf(12).apply { this[10] = 0xff.toByte(); this[11] = 0xff.toByte() }
        val output = parser.feed(byteArrayOf(4, 0, 4) + oversized + record + record)
        assertEquals(2, output.size)
        output.forEach { assertArrayEquals(record, it) }
        assertTrue(parser.feed(ByteArray(65_536)).isEmpty())
        assertArrayEquals(record, parser.feed(record).single())
    }

    @Test fun logFiveUsesTheCapturedTrailerIncludedInTheDeclaredLength() {
        val record = frame(5)
        assertEquals(0xff.toByte(), record.last())
        val decoded = RTBuddyPacket.parse(record).rtBuddyPayload as SensorDataWxBuddyPayload
        assertEquals(5, decoded.data.logType)
        val noTrailer = record.copyOf(record.size - 2).apply {
            val size = this.size - 12; this[10] = size.toByte(); this[11] = (size ushr 8).toByte()
        }
        assertThrows(IllegalArgumentException::class.java) { RTBuddyPacket.parse(noTrailer) }
        assertThrows(IllegalArgumentException::class.java) { RTBuddyPacket.parse(record + byteArrayOf(0)) }
    }

    @Test fun logFiveMotionAcceptsTheVaryingTwoByteTrailerFromTahoe() {
        val motion = ByteArray(58).apply {
            this[0] = 16 // Negotiated service in the captured connection.
            this[2] = 1 // HID input report ID.
        }
        for (sequence in listOf(0, 10, 129)) {
            val message = SensorDataWX.newBuilder().setSeq(sequence).setLogType(5)
                .addAnotherSensorStream(ByteString.copyFrom(motion)).build()
            val record = RTBuddyPacket.create(SensorDataWxBuddyPayload(message)).rawPacket
            for (trailer in listOf(byteArrayOf(0x23, 0), byteArrayOf(0x68, 1))) {
                trailer.copyInto(record, record.size - trailer.size)
                val decoded = RTBuddyPacket.parse(record).rtBuddyPayload as SensorDataWxBuddyPayload
                assertEquals(message, decoded.data)
            }
            val wrongReport = record.copyOf().apply { this[size - motion.size] = 2 }
            assertThrows(IllegalArgumentException::class.java) { RTBuddyPacket.parse(wrongReport) }
        }
    }

    @Test fun failedDescriptorWriteCanRetryAndSuccessfulWriteIsDeduplicated() {
        val writes = mutableListOf<AACPPacket>()
        var accept = false
        val manager = RTBuddyManager({ writes.add(it); accept }, { true }, { true }, { 9 }, { _, _ -> }, {}, {}, {})
        try {
            manager.requestDescriptors()
            assertEquals(1, writes.size)
            accept = true
            manager.requestDescriptors()
            manager.requestDescriptors()
            assertEquals(2, writes.size)
            writes.forEach {
                assertTrue(((it as RTBuddyPacket).rtBuddyPayload as SensorDataWxBuddyPayload).data.hasRequestAllDescriptors())
            }
        } finally { manager.close() }
    }

    @Test fun sensorIntentSuspendsAndResumesOnlyTheCapturedTransport() {
        val writes = CopyOnWriteArrayList<AACPPacket>()
        var current = true
        val manager = RTBuddyManager({ writes.add(it); true }, { true }, { current }, { 9 }, { _, _ -> }, {}, {}, {})
        try {
            manager.requestDescriptors(); manager.requestDescriptors()
            assertEquals(1, writes.size)
            assertTrue((writes.single() as RTBuddyPacket).let { (it.rtBuddyPayload as SensorDataWxBuddyPayload).data.hasRequestAllDescriptors() })
            assertTrue(manager.setHeadTrackingEnabled(true))
            fun lastInterval() = ((writes.last() as RTBuddyPacket).rtBuddyPayload as SensorDataWxBuddyPayload)
                .data.serviceSettings.configuration.toByteArray().let { data ->
                    (data[1].toInt() and 255) or ((data[2].toInt() and 255) shl 8)
                }
            assertEquals(40_000, lastInterval())
            manager.setSuspended(true)
            assertEquals(0, lastInterval())
            val paused = writes.size
            manager.setSuspended(true)
            assertEquals(paused, writes.size)
            manager.setSuspended(false)
            assertEquals(40_000, lastInterval())
            current = false
            val retired = writes.size
            assertFalse(manager.setHeadTrackingEnabled(false))
            manager.close()
            assertEquals(retired, writes.size)
        } finally { manager.close() }
    }

    @Test fun missedHeartReportsClearStaleReadingOnRetryAndStopOncePerAttempt() {
        val inactive = CountDownLatch(1)
        val states = CopyOnWriteArrayList<BuddyState>()
        val controls = CopyOnWriteArrayList<Int>()
        val sample = ByteArray(18).apply {
            this[1] = 72; this[2] = 180.toByte(); this[15] = 0x10
        }
        val report = RTBuddyPacket.create(SensorDataWxBuddyPayload(SensorDataWX.newBuilder()
            .setSeq(10).setLogType(3).setCommand(SensorCommand.newBuilder().setServiceValue(20)
                .setPayload(ByteString.copyFrom(sample))).build())).rawPacket
        var clock = 0L
        lateinit var manager: RTBuddyManager
        manager = RTBuddyManager({ true }, { packet ->
            if (packet.size == 11 && packet[6].toInt() == 0x30) {
                controls += packet[7].toInt()
                if (controls.size == 1) manager.feed(report)
            }
            true
        }, { true }, { 9 }, { _, _ -> }, {}, {}, {
            states += it
            if (it == BuddyState.INACTIVE) inactive.countDown()
        }, sourceClockNanos = { clock += 12_000_000_000L; clock })
        try {
            assertTrue(manager.setHeartRateEnabled(true))
            assertTrue(inactive.await(6, TimeUnit.SECONDS))
            assertEquals(listOf(BuddyState.WAITING, BuddyState.ACTIVE, BuddyState.WAITING, BuddyState.INACTIVE), states)
            assertEquals(listOf(1, 2, 1, 2), controls)
        } finally { manager.close() }
    }

    @Test fun failedHeartInitializationStopsWaitingAndUnknownFirmwareDoesNotGuessMotionService() {
        val inactive = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<AACPPacket>()
        val manager = RTBuddyManager({ writes.add(it); true }, { false }, { true }, { null }, { _, _ -> }, {}, {},
            { if (it == BuddyState.INACTIVE) inactive.countDown() })
        try {
            assertTrue(manager.setHeadTrackingEnabled(true))
            assertTrue(writes.isEmpty())
            assertTrue(manager.setHeartRateEnabled(true))
            assertTrue("Failed initialization must leave WAITING", inactive.await(2, TimeUnit.SECONDS))
        } finally { manager.close() }
    }
}
