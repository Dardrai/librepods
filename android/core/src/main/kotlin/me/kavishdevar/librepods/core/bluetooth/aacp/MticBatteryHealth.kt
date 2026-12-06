/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import me.kavishdevar.librepods.core.data.apple.BatteryHealthReading
import me.kavishdevar.librepods.core.data.apple.BatteryHealthTemperature

/** The A3064 and A3122 9B47 TMAP schemas. Offsets are relative to the row payload. */
internal enum class MticBatteryHealth(
    val model: String,
    val size: Int,
    private val sideOffset: Int,
    private val cyclesOffset: Int,
    private val capacityOffset: Int,
    private val chargingOffset: Int,
    private val wirelessOffset: Int,
    private val temperatureOffset: Int,
) {
    CASE("A3122", 962, -1, 0x5d, 0x69, 0x49, 0x51, 0x5f),
    BUD("A3064", 1015, 0x35, 0x85, 0x91, 0x71, 0x79, 0x87),
    BUD_CAPACITY("A3064", 213, 0x35, -1, 0x8d, -1, -1, -1);

    fun collect(bytes: ByteBuffer, rowOffset: Int, metrics: LongArray) {
        collectField(bytes, rowOffset, metrics, 0, sideOffset, 1)
        collectField(bytes, rowOffset, metrics, 1, cyclesOffset, 2)
        collectField(bytes, rowOffset, metrics, 2, capacityOffset, 2)
        collectField(bytes, rowOffset, metrics, 3, chargingOffset, 4)
        collectField(bytes, rowOffset, metrics, 4, wirelessOffset, 4)
        if (temperatureOffset >= 0) {
            collectField(bytes, rowOffset, metrics, 5, temperatureOffset, 2)
            collectField(bytes, rowOffset, metrics, 6, temperatureOffset + 2, 2)
            collectField(bytes, rowOffset, metrics, 7, temperatureOffset + 4, 2)
        }
    }

    private fun collectField(
        bytes: ByteBuffer, rowOffset: Int, metrics: LongArray, index: Int, fieldOffset: Int, width: Int,
    ) {
        if (fieldOffset < 0) return
        val offset = fieldOffset - rowOffset
        for (byte in maxOf(0, -offset) until minOf(width, bytes.remaining() - offset)) {
            val value = bytes.get(bytes.position() + offset + byte).toLong() and 0xff
            metrics[index] = metrics[index] or (value shl (byte * 8))
        }
    }

    fun reading(metrics: LongArray): BatteryHealthReading? {
        val side = metrics[0].toInt().takeIf { sideOffset >= 0 }
        if (side != null && side !in 1..2) return null
        val capacity = metrics[2].toInt().takeIf { it in 1 until 0xffff }
        if (this == BUD_CAPACITY && capacity == null) return null
        return BatteryHealthReading(
            model = model,
            budSide = side,
            cycleCount = metrics[1].toInt().takeIf { cyclesOffset >= 0 && it != 0xffff },
            capacityDeciMah = capacity?.let { if (this == BUD_CAPACITY) it else it * 10 },
            totalChargingSeconds = metrics[3].takeIf { chargingOffset >= 0 && it != 0xffff_ffffL },
            wirelessChargingSeconds = metrics[4].takeIf { wirelessOffset >= 0 && it != 0xffff_ffffL },
            temperature = temperature(metrics),
        )
    }

    private fun temperature(metrics: LongArray): BatteryHealthTemperature? {
        if (temperatureOffset < 0) return null
        val maximum = metrics[5].toShort().toInt()
        val average = metrics[6].toShort().toInt()
        val minimum = metrics[7].toShort().toInt()
        if (minimum == Short.MIN_VALUE.toInt() || maximum == Short.MAX_VALUE.toInt() ||
            average !in minimum..maximum) return null
        return BatteryHealthTemperature(minimum, average, maximum)
    }

    companion object {
        const val FIELD_COUNT = 8
        const val METADATA_SIZE = 25
        private const val MODEL = 0x20158200
        private const val EVENT = 0x20158201

        fun layout(metadata: ByteBuffer, payloadSize: Int): MticBatteryHealth? {
            var model: String? = null
            var event: Int? = null
            repeat(2) {
                if (metadata.remaining() < 8) return null
                val type = metadata.int
                val size = metadata.int
                if (size !in 0..metadata.remaining()) return null
                when (type) {
                    MODEL -> {
                        if (size != 5 || model != null) return null
                        val bytes = ByteArray(size).also(metadata::get)
                        model = bytes.toString(Charsets.US_ASCII)
                    }
                    EVENT -> {
                        if (size != 4 || event != null) return null
                        event = metadata.int
                    }
                    else -> return null
                }
            }
            if (metadata.hasRemaining()) return null
            return when {
                model == CASE.model && event == 0x00080001 && payloadSize == CASE.size -> CASE
                model == BUD.model && event == 0x00090000 && payloadSize == BUD.size -> BUD
                model == BUD_CAPACITY.model && event in setOf(0x00080000, 0x00080001) &&
                    payloadSize == BUD_CAPACITY.size -> BUD_CAPACITY
                else -> null
            }
        }
    }
}
