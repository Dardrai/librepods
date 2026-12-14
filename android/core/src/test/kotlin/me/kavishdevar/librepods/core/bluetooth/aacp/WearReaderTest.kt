/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import org.junit.Assert.*
import org.junit.Test

class WearReaderTest {
    private val reader = WearReader(7, 42)
    private val worn = "000010000d0008c73910035a0608071a02d901".hexToByteArray()
    private val table = "000010000d0008da1c10035a0608071a02d903".hexToByteArray()

    @Test fun oneReadAtATimeWithStrictDeadlineAndNoAutomaticRetry() {
        reader.reply(worn, 10)
        assertNull(reader.snapshot(11).state)
        assertEquals("52070807100218d901", reader.request(20, true)?.toHexString())
        assertNull(reader.request(100, false))
        reader.reply(worn, 20 + StemProbe.TIMEOUT_MS)
        assertEquals(WearTelemetry(7, 42, query = WearQuery.NO_REPLY), reader.snapshot(50_000))
        assertNotNull(reader.request(50_001, true))
        reader.reply(table, 50_002)
        assertEquals(WearTelemetry(7, 42, state = 3, source = WearSource.READ, ageSeconds = 1),
            reader.snapshot(51_002))
        reader.request(51_003, true)
        reader.clear()
        reader.reply(worn, 51_004)
        assertEquals(WearTelemetry(7, 42), reader.snapshot(51_005))
    }

    @Test fun unrelatedFeaturesAndFailuresCannotPublishAReading() {
        reader.request(0, true)
        reader.reply(worn.copyOf(worn.size - 1), 1)
        reader.reply(worn.clone().apply { this[lastIndex - 1] = 0x55 }, 2)
        reader.reply(worn.clone().apply { this[11] = 0x52 }, 3)
        assertTrue(reader.reading(4))
        reader.reply("000010000f0008c73910035a08080710011a02d901".hexToByteArray(), 5)
        assertEquals(WearTelemetry(7, 42, query = WearQuery.FAILED), reader.snapshot(6))
        reader.request(7, true)
        reader.reply(worn.clone().apply { this[lastIndex] = 0xff.toByte() }, 8)
        assertEquals(255, reader.snapshot(9).state)
    }

    private fun input(group: Int, state: Int) =
        "02040110010203040506070801020304050607080101000000000000".hexToByteArray().apply {
            this[20] = group.toByte()
            this[21] = state.toByte()
        }

    @Test fun passiveReportsAndManualReadsHaveIndependentCounts() {
        val detecting = input(2, 2)
        reader.input(detecting, 0, 28, 1)
        reader.input(detecting, 0, 28, 2)
        reader.request(3, true)
        reader.input(input(1, 8), 0, 28, 4)
        assertEquals(8, reader.snapshot(4).state)
        reader.reply(table, 5)
        reader.input(input(1, 8), 0, 28, 6)
        reader.input(input(1, 1), 0, 28, 7)
        reader.input(byteArrayOf(0) + input(3, 3).apply { this[22] = -1 }, 1, 28, 8)
        assertEquals(WearTelemetry(7, 42, 3, 255, WearSource.INPUT, 6, 3, 2), reader.snapshot(2_008))
    }

    @Test fun rejectBadLengthsHeaderClockGroupAndPadding() {
        val report = input(1, 1)
        for (i in listOf(0, 3, 5, 12, 20, 23, 27)) {
            reader.input(report.clone().apply { this[i] = 9 }, 0, 28, 0)
        }
        reader.input(input(2, 8), 0, 28, 0)
        reader.input(input(2, 3), 0, 28, 0)
        reader.input(report, -1, 28, 0)
        reader.input(report, 1, 28, 0)
        reader.input(report.copyOf(167), 0, 167, 0)
        assertEquals(WearTelemetry(7, 42), reader.snapshot(10))
    }
}
