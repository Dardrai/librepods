/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class FirmwarePacketMetadataTest {
    private fun msg(type: Int, seq: Int, bytes: ByteArray) = ByteBuffer.allocate(6 + bytes.size)
        .putShort(type.toShort()).putShort(bytes.size.toShort()).putShort(seq.toShort()).put(bytes).array()

    private fun wire(body: ByteArray) = byteArrayOf(4, 0, 4, 0, 0x4f, 0, body.size.toByte(), (body.size ushr 8).toByte()) + body

    @Test fun caseDataRangesRetainIndependentSequencesWithoutThePayload() {
        val payload = "never-export-this-ticket".toByteArray()
        val response = ByteBuffer.allocate(12 + payload.size).putShort(0).putShort(10).putInt(100)
            .putShort(40).putShort(payload.size.toShort()).put(payload).array()
        val inner = msg(7, 42, response)
        val trace = firmwarePacketMetadata(wire(msg(0x1b, 8, byteArrayOf(0, 1) + inner)))!!
        assertTrue(trace.bulk)
        assertEquals("wrapSeq=8 ep=1 seq=42 op=0x7 status=0 asset=10 offset=100 requested=40 bytes=${payload.size}", trace.text)
        assertFalse(trace.text.contains("never-export"))
    }

    @Test fun downstreamOffersIncludeTheirTypeAndFlags() {
        val offer = ByteBuffer.allocate(30).putInt(0x54455354).putShort(2).putShort(1)
            .putLong(0).putLong(0).putInt(8188).putShort(14).array()
        val packet = wire(msg(0x1b, 6, byteArrayOf(0, 1) + msg(5, 3, offer)))
        assertEquals("wrapSeq=6 ep=1 seq=3 op=0x5 asset=1 size=8188 parts=14 ticket=false tag=0x54455354 flags=0x2",
            firmwarePacketMetadata(packet)?.text)
    }

    @Test fun onlyNumericVersionsAreExportedFromInformationReplies() {
        val secret = "PRIVATEIDENTITY".toByteArray()
        val inf = ByteBuffer.allocate(10 + secret.size).putShort(0).putInt(3).putInt(secret.size).put(secret).array()
        val version = ByteBuffer.allocate(26).putShort(0).putInt(5).putInt(16)
            .putInt(9).putInt(1).putInt(47).putInt(0).array()
        assertEquals("ep=0 seq=1 op=0x4 status=0 property=3 size=${secret.size}",
            firmwarePacketMetadata(wire(msg(4, 1, inf)))?.text)
        assertTrue(firmwarePacketMetadata(wire(msg(4, 2, version)))!!.text.endsWith("version=9.1.47.0"))
    }

    @Test fun discoveryCapturesStatusProtocolAndPublicModelWithoutOtherVendorData() {
        fun text(op: Int, vararg body: Int) = firmwarePacketMetadata(
            wire(msg(op, 1, body.map { it.toByte() }.toByteArray())))!!.text
        assertTrue(text(1, 0, 7).endsWith("version=7"))
        assertTrue(text(2, 0, 0, 0, 6).endsWith("status=0 version=6 size=4"))
        assertTrue(text(2, 0, 2, 0, 4, 0, 0).endsWith("status=2 version=4 extension=0 size=6"))
        assertTrue(text(2, 0, 0, 0).endsWith("size=3"))
        val prefix = byteArrayOf(0xbc.toByte(), 9, 0x63, 0, 0x21, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 5)
        fun vendor(model: String) = firmwarePacketMetadata(wire(msg(0xffff, 1, prefix + model.toByteArray())))!!.text
        assertTrue(vendor("A3064").endsWith("model=A3064"))
        assertTrue(vendor("token").endsWith("size=22"))
    }

    @Test fun optionalFallbackOnlyDescribesRecognizedHeaders() {
        val secret = "private-ticket-and-device-name".toByteArray()
        val invalidReply = msg(4, 17, secret)
        val wrapped = wire(msg(0x1b, 5, byteArrayOf(0, 1) + invalidReply))
        assertNull(firmwarePacketMetadata(wrapped))
        val diagnostic = requireNotNull(firmwarePacketMetadata(wrapped, describeUndecoded = true))
        assertTrue(diagnostic.undecoded)
        assertEquals("undecoded wrapSeq=5 ep=1 seq=17 op=0x4 bodyBytes=${secret.size}", diagnostic.text)
        val truncated = wrapped.copyOf(wrapped.size - 1)
        assertEquals("undecoded control op=0x4f bytes=${truncated.size}", firmwarePacketMetadata(truncated, true)?.text)
        assertNull(firmwarePacketMetadata(secret, true))
        val other = byteArrayOf(4, 0, 4, 0, 0x1d, 0) + secret
        assertEquals("undecoded control op=0x1d bytes=${other.size}", firmwarePacketMetadata(other, true)?.text)
    }

    @Test fun crashOfferNamesTheAssetWithoutLoggingItsContents() {
        val offer = ByteBuffer.allocate(30).putInt(0x43525348).putShort(0x8a).putShort(1)
            .putLong(0).putLong(0).putInt(8308).putShort(1).array()
        val packet = wire(msg(0x1b, 51, byteArrayOf(0, 1) + msg(5, 1, offer)))
        assertEquals("wrapSeq=51 ep=1 seq=1 op=0x5 asset=1 size=8308 parts=1 ticket=false tag=0x43525348 flags=0x8a kind=CRSH",
            firmwarePacketMetadata(packet)?.text)
    }

    @Test fun malformedOrOtherTrafficNeverLeaksIntoTheTrace() {
        val payload = wire(msg(6, 1, ByteArray(8)))
        assertNull(firmwarePacketMetadata(payload.copyOfRange(0, payload.size - 1)))
        assertNull(firmwarePacketMetadata(payload.copyOf().apply { this[4] = 0x22 }))
        var nested = msg(3, 0, ByteArray(4))
        repeat(5) { nested = msg(0x1b, 0, byteArrayOf(0, 1) + nested) }
        assertNull(firmwarePacketMetadata(wire(nested)))
        assertNull(firmwarePacketMetadata(wire(msg(7, 1, ByteArray(12).apply { this[11] = 99 }))))
    }
}
