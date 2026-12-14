/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.ByteString
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StemGestureReportsTest {
    private val route = StemRoute({ 100L }) {}
    private val reader = route.stems
    private val driver = "06e0ff09ffa10176080095018101c0".hexToByteArray()
    private val relay = ("0600ff9501150026ff000a5100a1010901850176700082220109028502768000822201090385037690008222010904850476a000822201" +
        "0905850576b0008222010906850676c0008222010907850776d0008222010908850876e0008222010909850976c00a822201090a850a764800822201" +
        "090b850b767000822201090c850c768000822201090d850d769000822201090e850e76a000822201090f850f76b0008222010910851076c000822201" +
        "0911851176d0008222010912851276e00082220109d185d176980082220109d285d276d80082220109d385d3765000822201c0").hexToByteArray()

    private fun descriptor(id: Int, name: String, hid: ByteArray): SensorDescriptor {
        fun item(kind: Int, bytes: ByteArray) =
            byteArrayOf((if (kind == 4) 64 else bytes.size).toByte(), 0, 0, kind.toByte()) +
                bytes.copyOf((bytes.size + 3) / 4 * 4)
        fun text(value: String) = item(9, value.toByteArray())
        val raw = "d300000004000081".hexToByteArray() +
            text("VendorID") + item(4, "ac05000000000000".hexToByteArray()) +
            text("AccessoryService") + text(name) +
            text("LocationID") + item(4, "0200000000000000".hexToByteArray()) +
            text("ReportDescriptor") + item(10, hid)
        return SensorDescriptor.newBuilder().setServiceValue(id).setSensorDescriptor(ByteString.copyFrom(raw)).build()
    }

    private fun bind() {
        val data = SensorDataWX.newBuilder().setSeq(2).setLogType(3)
            .addSensorDescriptor(descriptor(4, "drvcomm", driver))
            .addSensorDescriptor(descriptor(17, "neorelay", relay)).build()
        reader.receive(data, byteArrayOf(), 0, false)
        assertEquals(17, reader.binding?.relay)
    }

    private fun report(counter: Int, edge: Int, classifier: Int) = ByteArray(20).apply {
        this[0] = 0xd1.toByte()
        this[1] = counter.toByte()
        this[10] = edge.toByte()
        this[11] = classifier.toByte()
    }

    private fun field(bytes: ByteArray, service: Int = 17, tag: Int = 58) =
        byteArrayOf(tag.toByte(), (bytes.size + 4).toByte(), 8, service.toByte(), 26, bytes.size.toByte()) + bytes

    private fun feed(input: ByteArray, enabled: Boolean = true, allowed: Boolean = true, type: Int = 3,
        owner: StemBinding? = reader.binding) {
        val body = byteArrayOf(8, 3, 16, type.toByte()) + input
        val packet = byteArrayOf(0, 0, 16, 0, body.size.toByte(), (body.size ushr 8).toByte()) + body
        reader.receive(SensorDataWX.parseFrom(body), packet, 100, allowed, gestureOwner = owner.takeIf { enabled })
    }

    @Test fun physicalEdgesAndClassificationsStaySeparateAcrossNativeCopiesAndRepeatedInputs() {
        bind()
        reader.subscribe()
        // L015 starts with D1 counters 3..5, reporting a hold before release. Clocks omitted.
        val down = report(3, 1, 0)
        val native = down.clone().apply { this[0] = 1 }
        val hold = report(4, 0, 3)
        feed(field(native, 8) + field(down) + field(down) + field(hold))
        feed(field(hold) + field(report(5, 2, 0)))
        val sample = reader.snapshot(100)
        assertEquals(3L, sample.count)
        assertEquals(StemGestureHistory(listOf(StemEvent(2, 0), StemEvent(0, 3), StemEvent(1, 0)), 1, 1, 1),
            sample.gestures)
        assertEquals(listOf(StemEventKind.UP, StemEventKind.HOLD, StemEventKind.DOWN),
            sample.gestures.recent.map { it.kind })
        assertTrue(sample.force.isEmpty() && sample.touch.isEmpty())
    }

    @Test fun retiredTestCannotAcceptGesturesFromTheSameIdsInAReplacementCatalog() {
        bind()
        reader.subscribe()
        val previous = checkNotNull(reader.binding)
        bind()
        val swipe = field(report(51, 0, 5))
        feed(swipe, owner = previous)
        assertEquals(StemGestureHistory(), reader.snapshot(100).gestures)
        feed(swipe)
        assertEquals(1, reader.snapshot(100).gestures.recognized)
    }

    @Test fun invalidShapesWrongServiceFeatureRepliesAndInactiveWindowsAreIgnored() {
        val swipe = report(50, 0, 6)
        bind()
        feed(field(swipe))
        reader.subscribe()
        feed(field(swipe), enabled = false)
        feed(field(swipe), allowed = false)
        feed(field(swipe), type = 1)
        feed(field(swipe, 8) + field(swipe.copyOf(19)) + field(swipe.copyOf(21)))
        feed(field(swipe, tag = 90) + field(swipe.clone().apply { this[0] = 1 }))
        assertEquals(0L, reader.snapshot(100).count)
        assertEquals(StemGestureHistory(), reader.snapshot(100).gestures)
        feed(field(swipe))
        assertEquals(StemEventKind.SWIPE_DOWN, reader.snapshot(100).gestures.recent.single().kind)
    }

    @Test fun everyClassifierUnknownRawValuesAndCounterWrapPreserveBoundedHistory() {
        bind()
        reader.subscribe()
        for (code in 1..6) feed(field(report(252 + code, 0, code)))
        feed(field(report(3, 1, 5)) + field(report(4, 2, 5)) + field(report(5, 0, 0)) +
            field(report(6, 0, 255)) + field(report(7, 254, 1)))
        val saved = reader.snapshot(100).gestures
        assertEquals(listOf(StemEventKind.SINGLE, StemEventKind.DOUBLE, StemEventKind.HOLD, StemEventKind.TRIPLE,
            StemEventKind.SWIPE_UP, StemEventKind.SWIPE_DOWN, StemEventKind.DOWN, StemEventKind.UP,
            StemEventKind.UNKNOWN, StemEventKind.UNKNOWN, StemEventKind.UNKNOWN), saved.recent.map { it.kind }.reversed())
        assertEquals(StemEvent(254, 1), saved.recent.first())
        assertEquals(6, saved.recognized)
        repeat(30) { feed(field(report(8 + it, 0, 5))) }
        val current = reader.snapshot(100).gestures
        assertEquals(12, current.recent.size)
        assertEquals(36, current.recognized)
        assertEquals(1, current.presses)
        assertEquals(1, current.releases)
        assertEquals(11, saved.recent.size)
    }

    @Test fun lastViewerRoleChangesAndReannouncementsClearCountersAndDuplicateHistory() {
        val input = field(report(1, 0, 1))
        bind()
        reader.subscribe()
        reader.subscribe()
        feed(input)
        reader.unsubscribe()
        assertEquals(1, reader.snapshot(100).gestures.recognized)
        reader.unsubscribe()
        reader.subscribe()
        assertEquals(StemGestureHistory(), reader.snapshot(100).gestures)
        feed(input)
        assertEquals(1, reader.snapshot(100).gestures.recognized)
        route.setRole(1)
        route.sync(false)
        assertEquals(StemGestureHistory(), reader.snapshot(100).gestures)
        feed(input)
        bind()
        assertEquals(StemGestureHistory(), reader.snapshot(100).gestures)
        feed(input)
        route.retireStemProvider()
        route.sync(false)
        feed(input)
        assertEquals(StemGestureHistory(), reader.snapshot(100).gestures)
        route.stemPrimarySettled()
        route.setRole(2)
        route.sync(false)
        bind()
        feed(input)
        assertEquals(1, reader.snapshot(100).gestures.recognized)
    }
}
