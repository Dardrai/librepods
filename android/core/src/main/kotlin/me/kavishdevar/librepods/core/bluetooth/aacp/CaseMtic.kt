/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.util.BitSet
import me.kavishdevar.librepods.core.data.apple.BatteryHealthReading

/** Tahoe reads each MTIC descriptor, its metadata and its payload before moving to the next part. */
internal class CaseMtic private constructor(
    val announcement: ByteArray, val id: Int, private val size: Int, private val parts: Int,
    private val readBatteryHealth: Boolean,
) {
    private enum class Section { HEADER, GLOBAL_METADATA, DESCRIPTOR, METADATA, PAYLOAD }
    private var section = Section.HEADER
    private val structure = ByteArray(44)
    private var readHealthMetadata = false
    private var healthLayout: MticBatteryHealth? = null
    private val healthFields = LongArray(MticBatteryHealth.FIELD_COUNT)
    private val readings = mutableMapOf<Int?, BatteryHealthReading>()
    private var start = 0
    private var end = 44
    private var part = 0
    private var payloadOffset = 0
    private var payloadLength = 0
    private val tableEnd = 44 + 40 * parts
    private val dataSections = BitSet()

    var offset = 0
        private set
    val requested get() = minOf(end - offset, 0xffff)
    var acknowledged = false
    var awaiting = false
    var result = 0
        private set

    val batteryHealth: List<BatteryHealthReading>
        get() = if (result == 1) readings.values.toList() else emptyList()

    fun reject() {
        result = 2
        readings.clear()
        healthFields.fill(0)
    }

    fun consume(data: ByteBuffer) {
        val count = data.remaining()
        if (result != 0 || count !in 1..requested) {
            reject()
            return
        }
        if (section == Section.HEADER || section == Section.DESCRIPTOR ||
            section == Section.METADATA && readHealthMetadata) {
            data.get(structure, offset - start, count)
        }
        if (section == Section.PAYLOAD) healthLayout?.collect(data, offset - start, healthFields)
        offset += count
        while (offset == end && result == 0) advance()
    }

    private fun advance() {
        val fields = ByteBuffer.wrap(structure)
        when (section) {
            Section.HEADER -> {
                val offer = ByteBuffer.wrap(announcement)
                val validHeader = fields.getInt(0) == 2 && fields.getInt(4) == 44 && fields.getInt(8) == size
                val sameVersion = fields.getLong(12) == offer.getLong(8) && fields.getLong(20) == offer.getLong(16)
                val validTable = fields.getInt(36) == 44 && fields.getInt(40) == parts * 40
                if (!validHeader || !sameVersion || !validTable) {
                    reject()
                    return
                }
                dataSection(Section.GLOBAL_METADATA, fields.getInt(28), fields.getInt(32))
            }
            Section.GLOBAL_METADATA -> descriptor()
            Section.DESCRIPTOR -> {
                if (fields.getInt(0) != 40) {
                    reject()
                    return
                }
                payloadOffset = fields.getInt(32)
                payloadLength = fields.getInt(36)
                val metadataLength = fields.getInt(28)
                readHealthMetadata = readBatteryHealth && fields.getInt(4) == TAG &&
                    metadataLength == MticBatteryHealth.METADATA_SIZE &&
                    MticBatteryHealth.entries.any { it.size == payloadLength }
                dataSection(Section.METADATA, fields.getInt(24), metadataLength)
            }
            Section.METADATA -> {
                healthLayout = if (readHealthMetadata) {
                    MticBatteryHealth.layout(ByteBuffer.wrap(structure, 0, MticBatteryHealth.METADATA_SIZE), payloadLength)
                } else null
                healthFields.fill(0)
                dataSection(Section.PAYLOAD, payloadOffset, payloadLength)
            }
            Section.PAYLOAD -> {
                healthLayout?.reading(healthFields)?.let { reading ->
                    val prior = readings[reading.budSide]
                    readings[reading.budSide] = reading.copy(
                        cycleCount = reading.cycleCount ?: prior?.cycleCount,
                        capacityDeciMah = reading.capacityDeciMah ?: prior?.capacityDeciMah,
                        totalChargingSeconds = reading.totalChargingSeconds ?: prior?.totalChargingSeconds,
                        wirelessChargingSeconds = reading.wirelessChargingSeconds ?: prior?.wirelessChargingSeconds,
                        wirelessChargingFraction = if (reading.totalChargingSeconds != null || reading.wirelessChargingSeconds != null)
                            reading.wirelessChargingFraction else prior?.wirelessChargingFraction,
                        temperature = reading.temperature ?: prior?.temperature,
                    )
                }
                healthFields.fill(0)
                healthLayout = null
                part++
                if (part == parts) result = 1 else descriptor()
            }
        }
    }

    private fun descriptor() = select(Section.DESCRIPTOR, 44 + part * 40, 40)

    private fun dataSection(next: Section, pos: Int, length: Int) {
        val firstOffset = if (length == 0) 0 else tableEnd
        if (length !in 0..size || pos !in firstOffset..size - length) {
            reject()
            return
        }
        val nextUsed = dataSections.nextSetBit(pos)
        if (nextUsed in pos until pos + length) {
            reject()
            return
        }
        dataSections.set(pos, pos + length)
        select(next, pos, length)
    }

    private fun select(next: Section, pos: Int, length: Int) {
        section = next
        start = pos
        offset = pos
        end = pos + length
    }

    companion object {
        const val TAG = 0x4d544943
        fun from(body: ByteArray, readBatteryHealth: Boolean = false): CaseMtic? {
            if (body.size != 30) return null
            val fields = ByteBuffer.wrap(body)
            val id = fields.getShort(6).toInt() and 0xffff
            val size = fields.getInt(24)
            val parts = fields.getShort(28).toInt() and 0xffff
            if (fields.int != TAG || fields.short.toInt() != 10 || id !in 1..65534) return null
            if (parts == 0 || size !in (44 + 40 * parts)..(1024 * 1024)) return null
            return CaseMtic(body, id, size, parts, readBatteryHealth)
        }
    }
}
