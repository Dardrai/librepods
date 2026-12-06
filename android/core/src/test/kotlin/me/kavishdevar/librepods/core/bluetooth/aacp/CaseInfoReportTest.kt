package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class CaseInfoReportTest {
    private fun packet(): ByteArray = byteArrayOf(4, 0, 4, 0, 0x23, 0) + ByteArray(25).apply {
        this[0] = 3; this[12] = 1; this[13] = 'X'.code.toByte()
        ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putShort(1, 0x4c).putInt(3, -1).putShort(7, 1)
        this[10] = 1; this[11] = 2; this[15] = 3; this[20] = 0x80.toByte()
    }

    @Test fun boundedV3PreservesUnsignedIdentityAndSplitVersionButDoesNotGrantCaseOwnership() {
        val report = parseCaseInfoReport(packet())!!
        assertEquals(0x4c, report.vendor)
        assertEquals(UInt.MAX_VALUE, report.product)
        assertEquals(0x8000000000030201uL, report.version)
        assertEquals("X", report.name)
    }

    @Test fun malformedLengthNameAndVersionCannotReplaceKnownMetadata() {
        val valid = packet()
        for (size in 0 until valid.size) assertNull(parseCaseInfoReport(valid.copyOf(size)))
        assertNull(parseCaseInfoReport(valid + 0))
        for ((offset, value) in listOf(6 to 4, 18 to 2, 19 to 0, 19 to 255, 20 to 1)) {
            assertNull(parseCaseInfoReport(valid.copyOf().apply { this[offset] = value.toByte() }))
        }
    }

    @Test fun normalCaseInfoFromBothTahoeConnectionsAgreesWithCaseUarpReadback() {
        val prefix = "040004002300034c0002320c00010000"
        val old = parseCaseInfoReport((prefix + "0c5a01300000150000000000000000").hexToByteArray())
        val current = parseCaseInfoReport((prefix + "1f5a01300000020000000000000000").hexToByteArray())
        assertEquals("9A348", old?.pro3Build())
        assertEquals("9B47", current?.pro3Build())
    }

    @Test fun caseBuildIsReadIndependentlyOfBothBudsOn8B34() {
        val report = parseCaseInfoReport("040004002300034c0002320c00010000195001300000020000000000000000".hexToByteArray())!!
        assertEquals(0x02005019uL, report.version)
        assertEquals("8B41", report.pro3Build())
        assertEquals("8B41a", report.copy(version = report.version or (1uL shl 48)).pro3Build())
        assertEquals("8B41z", report.copy(version = report.version or (26uL shl 48)).pro3Build())
        // Q is the first branch that uses the high branch fragment. 0x1234 uses both build fragments.
        assertEquals("8Q4660", report.copy(version = 0x123005004uL or (1uL shl 36)).pro3Build())
        for (invalid in listOf(0uL, 0x5000uL, report.version or (27uL shl 48),
                report.version or (1uL shl 56), report.version or (2uL shl 36))) {
            assertNull(report.copy(version = invalid).pro3Build())
        }
        assertNull(report.copy(vendor = 1).pro3Build())
        assertNull(report.copy(product = 1u).pro3Build())
        assertNull(report.copy(vendorSource = 2).pro3Build())
    }

    @Test fun laterCaseVersionDecodesFromItsOwnV3Packet() {
        val packet = "040004002300034c0002320c000100002b6401300000070000000000000000".hexToByteArray()
        val report = requireNotNull(parseCaseInfoReport(packet))
        assertEquals(0x0700642buL, report.version)
        assertEquals("10C123", report.pro3Build())
    }
}
