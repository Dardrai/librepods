/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.CodedInputStream
import java.io.IOException

/** Only the four reviewed Pro 3 WX features. No arbitrary sensor command API. */
internal enum class StemFeature(val id: Int, val maximum: Int) {
    DRIVER(0x82, 1), MASK(0xfa, 255), SELECTOR(0xd1, 12), GENERATE(0xd2, 1);

    fun service(pair: StemBinding) = if (this == DRIVER) pair.driver else pair.relay

    fun request(pair: StemBinding, set: Int?): ByteArray {
        val service = service(pair)
        require(service in 1..127 && pair.driver != pair.relay)
        val fields = byteArrayOf(8, service.toByte(), 16, 2)
        if (set == null) return byteArrayOf(0x52, 7) + fields + byteArrayOf(24, id.toByte(), 1)
        require(set in 0..maximum)
        val report = byteArrayOf(id.toByte(), set.toByte()) + if (this == GENERATE) ByteArray(7) else byteArrayOf()
        return byteArrayOf(0x42, (6 + report.size).toByte()) + fields + byteArrayOf(26, report.size.toByte()) + report
    }

    fun read(value: ByteArray): Int? {
        if (value.size != (if (this == GENERATE) 9 else 2) || value[0].toInt() and 255 != id) return null
        if ((2 until value.size).any { value[it] != 0.toByte() }) return null
        return (value[1].toInt() and 255).takeIf { it <= maximum }
    }
}

/** SET has no report id. A positive SET alone never verifies a value. */
internal data class StemReply(val service: Int, val status: Long, val report: ByteArray?) {
    companion object {
        fun parse(payload: ByteArray): StemReply? {
            // WX can batch sensor input and a single feature reply in the same frame.
            if (payload.size !in 10..(6 + 16_384)) return null
            val length = (payload[4].toInt() and 255) or ((payload[5].toInt() and 255) shl 8)
            if (length != payload.size - 6) return null
            if (payload[2].toInt() != 16 || (payload[0].toInt() or payload[1].toInt() or payload[3].toInt()) != 0) return null
            return try {
                parseBody(CodedInputStream.newInstance(payload, 6, payload.size - 6))
            } catch (ignored: IOException) { null }
        }

        private fun parseBody(input: CodedInputStream): StemReply? {
            var sequence = false
            var logType = false
            var reply: StemReply? = null
            while (!input.isAtEnd) {
                when (val tag = input.readTag()) {
                    8 -> sequence = if (sequence || !input.uint32()) return null else true
                    16 -> logType = if (logType || !input.uint32()) return null else true
                    58 -> if (!skipInput(input)) return null
                    74, 90 -> {
                        if (reply != null) return null
                        // Keep the previous reply bound after the six-byte header, tag and length.
                        val size = input.readUInt64()
                        if (size !in 2L..56L) return null
                        val limit = input.pushLimit(size.toInt())
                        reply = fields(input, tag == 90) ?: return null
                        input.popLimit(limit)
                    }
                    else -> return null
                }
            }
            return reply
        }

        // Field 7 carries a service and a single opaque input report. Never scan it for replies.
        private fun skipInput(input: CodedInputStream): Boolean {
            val size = input.readUInt64()
            if (size !in 5L..16_384L) return false
            val limit = input.pushLimit(size.toInt())
            if (input.readTag() != 8 || input.readUInt64() !in 1L..127L || input.readTag() != 26) return false
            val length = input.readUInt64()
            if (length <= 0 || length != input.bytesUntilLimit.toLong()) return false
            input.skipRawBytes(length.toInt())
            input.popLimit(limit)
            return true
        }

        private fun fields(input: CodedInputStream, get: Boolean): StemReply? {
            var service: Long? = null
            var status: Long? = null
            var bytes: ByteArray? = null
            while (!input.isAtEnd) {
                when (input.readTag()) {
                    8 -> service = if (service == null) input.readUInt64() else return null
                    16 -> status = if (status == null) input.readUInt64() else return null
                    26 -> bytes = if (get && bytes == null) input.readByteArray() else return null
                    else -> return null
                }
            }
            val code = status ?: 0L
            val provider = service?.takeIf { it in 1L..127L } ?: return null
            if (code !in 0L..0xffff_ffffL || get && bytes == null) return null
            return StemReply(provider.toInt(), code, bytes)
        }

        private fun CodedInputStream.uint32() = readUInt64() in 0L..0xffff_ffffL
    }
}
