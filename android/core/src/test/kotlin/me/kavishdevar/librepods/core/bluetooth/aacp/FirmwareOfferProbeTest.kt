/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class FirmwareOfferProbeTest {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val header = hex("000000030000002c0110d88f00000009000000010000002f0000000000000324000000000000002c000002f8")
    private val table = ByteBuffer.allocate(760).apply {
        repeat(19) { index ->
            putInt(40)
            putInt(if (index == 12) 0x46544142 else 0x41554348)
            repeat(4) { putInt(0) }
            putInt(804); putInt(0); putInt(804); putInt(100)
        }
    }.array()
    private val offer = requireNotNull(FirmwareOffer.fromSuperBinary(header + table))
    private val body = hex("000000000001000700000009000000010000002f000000000110d88f0013")

    @Test fun caseAndBudProgressOnlyCountTheirOwnActualImageBytes() {
        val indexed = table.copyOf()
        val row = ByteBuffer.wrap(indexed)
        row.putInt(4, 0x42415050) // BAPP
        row.putInt(24, 804); row.putInt(28, 196)
        row.putInt(32, 1_000); row.putInt(36, 20)
        row.putInt(12 * 40 + 32, 2_000) // FTAB
        val offer = requireNotNull(FirmwareOffer.fromSuperBinary(header + indexed))
        assertFalse(offer.containsImageBytes("A3122", 804, 196))
        assertTrue(offer.containsImageBytes("A3122", 999, 2))
        assertFalse(offer.containsImageBytes("A3122", 1020, 1))
        assertFalse(offer.containsImageBytes("A3064", 1000, 20))
        assertTrue(offer.containsImageBytes("A3064", 2000, 1))
        assertFalse(offer.containsImageBytes("A3122", 2000, 1))
    }

    @Test fun appliesTheDeclaredWireLengthAndRejectsBadIndexes() {
        assertArrayEquals(body, offer.body(7))
        assertNull(FirmwareOffer.fromSuperBinary(header + table.copyOf(759)))
        val outOfBounds = table.copyOf()
        ByteBuffer.wrap(outOfBounds).putInt(32, -1)
        assertNull(FirmwareOffer.fromSuperBinary(header + outOfBounds))
        val missingBuds = table.copyOf()
        ByteBuffer.wrap(missingBuds).putInt(12 * 40 + 4, 0)
        assertNull(FirmwareOffer.fromSuperBinary(header + missingBuds))
    }

    private fun offerWithCaseRows(family: FirmwareFamily, tags: List<String>): FirmwareOffer {
        val rows = table.copyOf()
        val row = ByteBuffer.wrap(rows)
        tags.forEachIndexed { index, tag ->
            row.position(index * 40 + 4)
            row.put(tag.encodeToByteArray())
            row.putInt(index * 40 + 32, 1_000 + 100 * index)
        }
        return requireNotNull(FirmwareOffer.fromSuperBinary(header + rows, family))
    }

    @Test fun onlyTheVerifiedFamilyCanOwnImageProgressAndCaseSupport() {
        val layouts = mapOf(
            "A3122" to listOf("BAPP", "NERF", "ROSE", "STFW"),
            "A2700" to listOf("NERF", "R1FW", "STFW"),
            "A2968" to listOf("NERF", "R1FW", "STFC"),
            "A3058" to listOf("STFW"),
            "A3059" to listOf("NERF", "STFW"),
            "A3530" to listOf("STFW"),
            "A3529" to listOf("NERF", "STFW"),
        )
        for (family in FirmwareFamily.entries) {
            val tags = layouts.getValue(family.caseModel)
            val offer = offerWithCaseRows(family, tags)
            assertTrue(offer.hasCaseImages)
            for (bud in family.budModels) {
                assertTrue(offer.containsImageBytes(bud, 804, 1))
                assertFalse(offer.containsImageBytes(bud, 1_000, 1))
            }
            assertFalse(offer.containsImageBytes(family.caseModel, 804, 1))
            for (index in tags.indices) {
                assertTrue(offer.containsImageBytes(family.caseModel, 1_000L + 100 * index, 1))
                assertFalse(offerWithCaseRows(family, tags - tags[index]).hasCaseImages)
            }
            for (other in layouts.keys - family.caseModel) assertFalse(offer.containsImageBytes(other, 1_000, 1))
            assertFalse(offer.containsImageBytes(null, 804, 1))
            assertFalse(offerWithCaseRows(family, tags + tags.last()).hasCaseImages)
            assertFalse(offerWithCaseRows(family, tags + "BAPP").hasCaseImages)
        }
    }

    @Test fun pro2DualCasePackageCountsOnlyTheConnectedCasesImage() {
        val both = listOf("NERF", "R1FW", "STFC", "STFW")
        val lightning = offerWithCaseRows(FirmwareFamily.PRO_2_LIGHTNING, both)
        val usbc = offerWithCaseRows(FirmwareFamily.PRO_2_USBC, both)
        assertTrue(lightning.hasCaseImages)
        assertTrue(usbc.hasCaseImages)
        assertFalse(lightning.containsImageBytes("A2700", 1_200, 100))
        assertTrue(lightning.containsImageBytes("A2700", 1_300, 100))
        assertTrue(usbc.containsImageBytes("A2968", 1_200, 100))
        assertFalse(usbc.containsImageBytes("A2968", 1_300, 100))
        assertFalse(offerWithCaseRows(FirmwareFamily.PRO_2_LIGHTNING, both - "STFW").hasCaseImages)
        assertFalse(offerWithCaseRows(FirmwareFamily.PRO_2_USBC, both - "STFC").hasCaseImages)
    }

    private class Peer(val recv: (Int, ByteArray) -> Unit)

    private fun exchange(
        active: Int = 9, staged: Int = 0, model: String = "A3064", versionReply: String = "000000060000",
        onOffer: Peer.() -> Unit = {},
    ): Pair<FirmwareOfferResult, List<Int>> = runBlocking {
        val writes = mutableListOf<Int>()
        lateinit var probe: FirmwareOfferProbe
        val peer = Peer({ type, content ->
            val frame = ByteBuffer.allocate(14 + content.size)
                .put(byteArrayOf(4, 0, 4, 0, 0x4f, 0, (6 + content.size).toByte(), 0))
                .putShort(type.toShort()).putShort(content.size.toShort()).putShort(73).put(content).array()
            probe.feed(frame)
        })
        probe = FirmwareOfferProbe(7, {}) { frame ->
            val type = ByteBuffer.wrap(frame).getShort(8).toInt() and 0xffff
            writes.add(type)
            when (type) {
                0 -> peer.recv(0, byteArrayOf())
                1 -> peer.recv(2, hex(versionReply))
                0xffff -> peer.recv(0xffff, hex("bc09630021000000000000000100000005") + model.toByteArray())
                3 -> {
                    val property = ByteBuffer.wrap(frame).getInt(14)
                    val data = ByteBuffer.allocate(26).putShort(0).putInt(property).putInt(16)
                        .putInt(if (property == 5) active else staged)
                        .putInt(if (property == 5) 1 else 0).putInt(if (property == 5) 47 else 0).putInt(0).array()
                    peer.recv(4, data)
                }
                5 -> { assertArrayEquals(body, frame.copyOfRange(14, frame.size)); peer.onOffer() }
                0x0c -> { assertArrayEquals(hex("0007"), frame.copyOfRange(14, frame.size)); peer.recv(0x10, hex("0007")) }
            }
            true
        }
        probe.run(offer) to writes
    }

    @Test fun reportsPullOnlyForThisAssetAndRescindsWithoutServingBytes() {
        val (result, writes) = exchange(active = 8, versionReply = "00000005") {
            recv(0x0d, body)
            recv(6, hex("000800000000002c"))
            recv(6, hex("0007ffffffff002c"))
            recv(6, hex("000700000000002c"))
        }
        assertEquals(FirmwareOfferResult(FirmwareOfferOutcome.DATA_REQUESTED, requestedOffset = 0,
            requestedLength = 44, withdrawn = true, offerSent = true), result)
        assertEquals(listOf(0, 1, 0xffff, 3, 3, 5, 0x0c), writes)
    }

    @Test fun preservesAReportedDenialAndAcknowledgesItsFlags() {
        val (result, writes) = exchange(model = "A3063") { recv(9, hex("00070202")) }
        assertEquals(0x0202, result.processingFlags)
        assertEquals(FirmwareOfferOutcome.PROCESSED, result.outcome)
        assertTrue(result.withdrawn)
        assertEquals(listOf(5, 0x0f, 0x0c), writes.takeLast(3))
    }

    @Test fun neverOffersToOtherModelsNewerFirmwareOrABudWithStagedFirmware() {
        for ((reply, reason) in listOf(exchange(model = "A3048") to FirmwareOfferOutcome.INCOMPATIBLE,
            exchange(model = "A3122") to FirmwareOfferOutcome.INCOMPATIBLE,
            exchange(active = 10) to FirmwareOfferOutcome.DOWNGRADE, exchange(staged = 9) to FirmwareOfferOutcome.BUSY)) {
            assertEquals(reason, reply.first.outcome)
            assertFalse(5 in reply.second)
        }
    }

    @Test fun recordsTheLiveSameVersionAbandonmentAndConfirmsWithdrawal() {
        val (result, writes) = exchange(active = 9, model = "A3063", versionReply = "00000006") { recv(9, hex("00070003")) }
        assertEquals(FirmwareOfferResult(FirmwareOfferOutcome.PROCESSED, processingFlags = 3,
            withdrawn = true, offerSent = true), result)
        assertEquals(listOf(0, 1, 0xffff, 3, 3, 5, 0x0f, 0x0c), writes)
    }
}
