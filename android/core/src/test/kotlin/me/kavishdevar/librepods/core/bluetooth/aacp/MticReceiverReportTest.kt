/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class MticReceiverReportTest {
    private val data = MticDiagnosticTestData
    private fun bud(event: Int, size: Int, fill: ByteBuffer.() -> Unit = {}): MticDiagnosticTestData.Row {
        val bytes = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put(0x35, 2).put(0x50, 1).putInt(0x40, 0x9102f0).putInt(0x4c, event)
        bytes.fill()
        return MticDiagnosticTestData.Row(data.metadata(event), bytes.array())
    }

    private fun read(row: MticDiagnosticTestData.Row, model: String = "A3063"): MticValues? {
        val a = data.complete(listOf(row), peerModel = model)
        return a.report(a.rows.single())?.values
    }

    @Test fun reviewedBudFieldsRespectSignedWidthsAndLayoutVersions() {
        val rows = listOf(
            bud(0x10000, 595) { put(0x51, 2).putInt(0x71, -1).putInt(0x90, 8)
                .putShort(0x94, -4).putShort(0xac, -3).putShort(0xdc, 11).putShort(0xde, 12).putShort(0xe0, -5) } to
                MticValues.Dsp(2, 4294967295, 8, -4, -3, 11, 12, -5),
            bud(0x100000, 114) { putShort(0x52, 1).putShort(0x5a, 2).putShort(0x5e, 3)
                .putShort(0x60, 4).putShort(0x62, 5) } to MticValues.Volume(1, 2, 3, 4, 5),
            bud(0x140000, 141) { putInt(0x51, -2).putInt(0x82, 2).putInt(0x86, 1) } to
                MticValues.DynamicCharge(4294967294, 2, 1),
            bud(0x170000, 111) { put(0x51, -1).putShort(0x52, 258).put(0x5a, 2).putInt(0x5f, 600)
                .putShort(0x63, 1).put(0x65, 3).put(0x66, 4).put(0x69, 5).put(0x6d, 6) } to
                MticValues.Connection(255, 258, 2, 600, 1, 3, 4, 5, 6),
            bud(0x180000, 107) { putShort(0x51, 1).put(0x53, 2).put(0x54, 3)
                .putShort(0x59, 4).putShort(0x5b, 5) } to MticValues.Conversation(1, 2, 3, 4, 5),
            bud(0x190000, 155) { putShort(0x51, 5).putShort(0x53, 1).putShort(0x55, 2)
                .putShort(0x5b, 3).putShort(0x61, 4).putShort(0x63, 7).putInt(0x65, 8).putInt(0x6d, 9) } to
                MticValues.ConversationDaily(5, 1, 2, 3, 4, 7, 8, 9),
            bud(0x220000, 132) { putShort(0x52, 1).putShort(0x54, 2).putShort(0x5a, 3)
                .putShort(0x5c, 4).putInt(0x70, -100000) } to MticValues.Stem(1, 2, 3, 4, -100000),
            bud(0x230000, 141) { putShort(0x52, 5).putShort(0x54, 6).putShort(0x5a, 7)
                .putShort(0x5c, 8).putShort(0x5e, -2).putShort(0x60, -3).putShort(0x68, -4).putInt(0x75, 13) } to
                MticValues.Swipe(5, 6, 7, 8, -2, -3, -4, 13),
        )
        for ((row, expected) in rows) {
            assertEquals(expected, read(row))
            assertNull(read(row.copy(payload = row.payload + 0)))
            assertNull(read(row.copy(payload = row.payload.copyOf(row.payload.size - 1))))
            for (offset in listOf(0x40, 0x4e, 0x35, 0x50)) {
                assertNull(read(row.copy(payload = row.payload.copyOf().also { it[offset] = -1 })))
            }
        }
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        assertTrue(archive.retain(1, data.complete(rows.map { it.first })))
        val exported = Json.parseToJsonElement(archive.exportJson()).jsonObject
        assertEquals("2", exported.getValue("version").jsonPrimitive.content)
        assertEquals(8, exported.getValue("reports").jsonArray.size)
    }

    @Test fun invalidCaseComponentNeverShowsAsAChargeFromZero() {
        val bytes = ByteBuffer.allocate(61).order(ByteOrder.LITTLE_ENDIAN)
        bytes.position(0x15)
        bytes.put("9B47".toByteArray())
        bytes.putInt(0x25, 0xf0001).put(0x29, 3).put(0x2a, 21).put(0x2b, 91).putShort(0x2f, 270)
            .put(0x33, 1).put(0x34, 4).put(0x35, 78).put(0x38, 0).put(0x3a, 99)
        val row = MticDiagnosticTestData.Row(data.metadata(0xf0001, "A3122"), bytes.array())
        val result = MticValues.Charge(3, 270, MticValues.Levels(21, 91), MticValues.Levels(4, 78), null)
        assertEquals(result, read(row, "A3122"))
        val delayed = data.complete(listOf(row), peerModel = "A3122", firmware = null)
        assertEquals(result, delayed.report(delayed.rows.single())?.values)
        assertNull(delayed.copy(activeFirmware = "9B48").report(delayed.rows.single()))
        assertNull(read(row))
        bytes.put(0x33, 2).put(0x38, 1).put(0x39, -1).put(0x2a, 101)
        assertEquals(result.copy(case = null, left = null), read(row, "A3122"))
        bytes.put(0x39, 0)
        assertEquals(MticValues.Levels(0, 99), (read(row, "A3122") as MticValues.Charge).right)
        bytes.put(0x19, 1)
        assertNull(read(row, "A3122"))
        bytes.put(0x19, 0).putInt(0x25, 0xf0000)
        assertNull(read(row, "A3122"))
    }

    @Test fun mixedCollectorsAndAlternateStreamsRemainRaw() {
        val row = data.audio()
        val bytes = ByteBuffer.wrap(row.payload).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putShort(0x71, -1).putShort(0x7b, -2).putInt(0x7d, -3).putInt(0x81, 4).put(0x1b1, -1).put(0x1bd, 2)
        val audio = read(row) as MticValues.Audio
        assertEquals(65535, audio.raw69.last())
        assertEquals(65534, audio.raw73.last())
        assertEquals(4294967293L, audio.silentPackets)
        assertEquals(4L, audio.loudPackets)
        assertEquals(255, audio.swapRequests)
        assertEquals(2, audio.swapsCompleted)
        bytes.put(0x51, 1)
        assertFalse((read(row) as MticValues.Audio).timingLayout)
        bytes.put(0x51, 2).put(0x52, 0)
        assertFalse((read(row) as MticValues.Audio).timingLayout)
        bytes.putInt(0x40, 0x9015c0)
        assertNull(read(row))
    }

    @Test fun summariesOutliveRawEvictionButNeitherOptOutNorClear() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        repeat(70) { assertTrue(archive.retain(1, data.complete(sequence = it.toLong()))) }
        assertFalse(archive.retain(1, data.complete(sequence = 6)))
        archive.retireSession(1)
        val state = archive.state.value
        assertEquals(64, state.reports.size)
        assertEquals(6L, state.reports.first().sequence)
        assertEquals(16, state.assets.size)
        assertTrue(state.reports.all { it.retired && it.nearbyPlayback == null })
        archive.clear()
        assertTrue(archive.state.value.reports.isEmpty())
        assertTrue(archive.retain(2, data.complete(token = archive.captureToken!!)))
        archive.setEnabled(false)
        assertTrue(archive.state.value.reports.isEmpty())
        assertTrue(archive.state.value.assets.isEmpty())
    }
}
