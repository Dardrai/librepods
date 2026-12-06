/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import me.kavishdevar.librepods.core.data.apple.BatteryHealthReading
import me.kavishdevar.librepods.core.data.apple.BatteryHealthTemperature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MticBatteryHealthTest {
    @Test fun caseAndEachBudUseTheirOwnSchemaAcrossFragmentedRanges() {
        val case = bytes(962).putShort(0x5d, 15).putShort(0x69, 502)
            .putInt(0x49, 3_900_012).putInt(0x51, 2_500_001)
            .putShort(0x5f, 39).putShort(0x61, 24).putShort(0x63, 12).array()
        val left = bytes(1015).put(0x35, 2).putShort(0x85, 100)
            .putInt(0x71, Int.MIN_VALUE + 37).putInt(0x79, 45)
            .putShort(0x87, 38).putShort(0x89, 27).putShort(0x8b, -5).array()
        val right = bytes(1015).put(0x35, 1).putShort(0x85, 4)
            .putShort(0x91, 56).putInt(0x79, -1)
            .putShort(0x87, 36).putShort(0x89, 28).putShort(0x8b, 12).array()
        val leftCapacity = bytes(213).put(0x35, 2).putShort(0x8d, 583).array()
        val rows = listOf(
            Row("A3122", 0x80001, case), Row("A3064", 0x90000, left),
            Row("A3064", 0x90000, right), Row("A3064", 0x80000, leftCapacity),
        )
        val readings = read(rows, enabled = true)
        assertEquals(
            listOf(
                BatteryHealthReading("A3122", null, 15, 5020, 3_900_012, 2_500_001, BatteryHealthTemperature(12, 24, 39)),
                BatteryHealthReading("A3064", 2, 100, 583, 2_147_483_685, 45, BatteryHealthTemperature(-5, 27, 38)),
                BatteryHealthReading("A3064", 1, 4, 560, 0, null, BatteryHealthTemperature(12, 28, 36)),
            ),
            readings,
        )
        assertTrue(read(rows, enabled = false).isEmpty())
    }

    @Test fun invalidTemperaturesLeaveOtherMetricsIntact() {
        val case = bytes(962).putShort(0x5d, 15).putShort(0x5f, 16)
            .putShort(0x61, 25).putShort(0x63, 12).array()
        val bud = bytes(1015).put(0x35, 2).putShort(0x85, 25)
            .putShort(0x87, Short.MAX_VALUE).putShort(0x89, 27).putShort(0x8b, 5).array()
        assertEquals(
            listOf(
                BatteryHealthReading("A3122", null, 15, null, 0, 0),
                BatteryHealthReading("A3064", 2, 25, null, 0, 0),
            ),
            read(listOf(Row("A3122", 0x80001, case), Row("A3064", 0x90000, bud)), enabled = true),
        )
    }

    @Test fun unknownMetadataPayloadAndSideDoNotProduceReadings() {
        val rows = listOf(
            Row("A3063", 0x90000, ByteArray(1015)),
            Row("A3122", 0x90000, ByteArray(962)),
            Row("A3122", 0x80001, ByteArray(961)),
            Row("A3122", 0x80001, ByteArray(962), modelTag = 10),
            Row("A3064", 0x90000, bytes(1015).put(0x35, 3).array()),
            Row("A3064", 0x80001, bytes(213).put(0x35, 2).array()),
        )
        assertTrue(read(rows, enabled = true).isEmpty())
    }

    @Test fun malformedLaterRangeCannotPublishAnEarlierValidRow() {
        val rows = listOf(
            Row("A3122", 0x80001, ByteArray(962)),
            Row("A3064", 0x90000, ByteArray(1015)),
        )
        val (offer, asset) = asset(rows)
        // Make the last descriptor's payload overlap the first row's metadata.
        ByteBuffer.wrap(asset).putInt(84 + 32, 124)
        val mtic = feed(offer, asset, enabled = true)
        assertEquals(2, mtic.result)
        assertTrue(mtic.batteryHealth.isEmpty())
    }

    private data class Row(
        val model: String, val event: Int, val payload: ByteArray, val modelTag: Int = 0x20158200,
    )

    private fun bytes(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun read(rows: List<Row>, enabled: Boolean): List<BatteryHealthReading> {
        val (offer, asset) = asset(rows)
        val mtic = feed(offer, asset, enabled)
        assertEquals(1, mtic.result)
        return mtic.batteryHealth
    }

    private fun feed(offer: ByteArray, asset: ByteArray, enabled: Boolean): CaseMtic {
        val mtic = checkNotNull(CaseMtic.from(offer, readBatteryHealth = enabled))
        while (mtic.result == 0) {
            assertTrue(mtic.batteryHealth.isEmpty())
            val count = minOf(mtic.requested, 7)
            assertTrue(count > 0)
            mtic.consume(ByteBuffer.wrap(asset, mtic.offset, count))
        }
        return mtic
    }

    private fun asset(rows: List<Row>): Pair<ByteArray, ByteArray> {
        val tableEnd = 44 + 40 * rows.size
        val size = tableEnd + rows.sumOf { 25 + it.payload.size }
        val offer = ByteBuffer.allocate(30).putInt(CaseMtic.TAG).putShort(10).putShort(1)
            .putLong(0).putLong(0).putInt(size).putShort(rows.size.toShort()).array()
        val asset = ByteBuffer.allocate(size).putInt(2).putInt(44).putInt(size)
            .putLong(0).putLong(0).putInt(0).putInt(0).putInt(44).putInt(40 * rows.size)
        var dataOffset = tableEnd
        rows.forEachIndexed { index, row ->
            val metadata = ByteBuffer.allocate(25).putInt(row.modelTag).putInt(5)
                .put(row.model.toByteArray()).putInt(0x20158201).putInt(4).putInt(row.event).array()
            asset.position(44 + 40 * index)
            asset.putInt(40).putInt(CaseMtic.TAG).putLong(0).putLong(0)
                .putInt(dataOffset).putInt(metadata.size)
                .putInt(dataOffset + metadata.size).putInt(row.payload.size)
            asset.position(dataOffset)
            asset.put(metadata).put(row.payload)
            dataOffset = asset.position()
        }
        return offer to asset.array()
    }
}
