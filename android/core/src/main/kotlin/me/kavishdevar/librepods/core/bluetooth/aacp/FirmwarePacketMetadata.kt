/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer

data class FirmwarePacketMetadata(val text: String, val bulk: Boolean, val undecoded: Boolean = false)

fun firmwarePacketMetadata(packet: ByteArray, describeUndecoded: Boolean = false): FirmwarePacketMetadata? {
    if (!validAacpMessage(packet)) return null
    val opcode = packet[4].toInt() and 255
    return when (opcode) {
        0x22 -> if (packet.size == 6) FirmwarePacketMetadata("case-info request", false) else null
        0x23 -> parseCaseInfoReport(packet)?.let {
            FirmwarePacketMetadata("case-info build=${it.pro3Build() ?: "unmapped"} vendor=${it.vendor} " +
                "source=${it.vendorSource} product=${it.product} rawVersion=0x${it.version.toString(16)}", false)
        }
        0x4f -> UarpTraceReader(packet).decode(describeUndecoded)
        else -> null
    } ?: if (describeUndecoded) FirmwarePacketMetadata("undecoded control op=0x${opcode.toString(16)} bytes=${packet.size}", true, true) else null
}

private class UarpTraceReader(private val bytes: ByteArray) {
    private var cursor = 8
    private var length = 0
    private fun byte(i: Int) = bytes[i].toInt() and 255
    private fun word(offset: Int) = (byte(cursor + offset) shl 8) or byte(cursor + offset + 1)
    private fun u32(offset: Int) = (word(offset).toLong() shl 16) or word(offset + 2).toLong()

    fun decode(describeUndecoded: Boolean): FirmwarePacketMetadata? {
        if (bytes.size < 14 || byte(6) + (byte(7) shl 8) != bytes.size - 8) return null
        var endpoint = 0
        val route = StringBuilder()
        // The firmware needs one wrapper; bound nesting before reading any peer-supplied offset.
        repeat(5) {
            if (cursor + 6 > bytes.size) return null
            val type = word(0)
            length = word(2)
            val seq = word(4)
            cursor += 6
            if (length != bytes.size - cursor) return null
            if (type != 0x1b) {
                val fields = fields(type) ?: return if (describeUndecoded)
                    FirmwarePacketMetadata("undecoded ${route}ep=$endpoint seq=$seq op=0x${type.toString(16)} bodyBytes=$length", true, true)
                    else null
                return FirmwarePacketMetadata("${route}ep=$endpoint seq=$seq op=0x${type.toString(16)} $fields",
                    type == 6 || type == 7 || type == 0x1c)
            }
            if (length < 8) return null
            endpoint = word(0)
            route.append("wrapSeq=").append(seq).append(' ')
            cursor += 2
        }
        return null
    }

    private fun fields(type: Int): String? = when (type) {
        1 -> if (length == 2) "version=${word(0)}" else "size=$length"
        2 -> when (length) {
            4 -> "status=${word(0)} version=${word(2)} size=$length"
            6 -> "status=${word(0)} version=${word(2)} extension=${word(4)} size=$length"
            else -> "size=$length"
        }
        0xffff -> FirmwareUpdateWire.modelFromReply(ByteBuffer.wrap(bytes, cursor, length))
            ?.let { "model=$it" } ?: "size=$length"
        3 -> if (length == 4) "property=${u32(0)}" else null
        4 -> information()
        5, 0x0d -> if (length == 30)
            "asset=${word(6)} size=${u32(24)} parts=${word(28)} ticket=${u32(0) == 0x494d344dL} " +
                "tag=0x${u32(0).toString(16)} flags=0x${word(4).toString(16)}" +
                (if (u32(0) == 0x43525348L) " kind=CRSH" else "") else null
        6 -> if (length == 8) "asset=${word(0)} offset=${u32(2)} requested=${word(6)}" else null
        7 -> response()
        else -> status(type)
    }

    private fun information(): String? {
        if (length < 10 || u32(6) != (length - 10).toLong()) return null
        val property = u32(2)
        val version = if (word(0) == 0 && property in 5L..6L && length == 26)
            " version=" + (0..3).joinToString(".") { u32(10 + it * 4).toString() } else ""
        return "status=${word(0)} property=$property size=${u32(6)}$version"
    }

    private fun response(): String? {
        if (length < 12 || word(10) != length - 12) return null
        return "status=${word(0)} asset=${word(2)} offset=${u32(4)} requested=${word(8)} bytes=${word(10)}"
    }

    private fun status(type: Int): String? = when (type) {
        8, 0x0e -> if (length == 2) "flags=${word(0)}" else null
        9, 0x0f -> if (length == 4) "asset=${word(0)} flags=${word(2)}" else null
        0x0b -> if (length == 4) "status=${word(0)} disposition=${word(2)}" else null
        0x0c, 0x10 -> if (length == 2) "asset=${word(0)}" else null
        0x17, 0x19 -> if (length == 2) "peer=${word(0)}" else null
        0x18, 0x1a, 0x1c -> if (length == 4) "status=${word(0)} peer=${word(2)}" else null
        else -> "size=$length"
    }
}
