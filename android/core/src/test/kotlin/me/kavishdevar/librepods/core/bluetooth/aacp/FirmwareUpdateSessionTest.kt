/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import me.kavishdevar.librepods.core.data.apple.BatteryHealthReading
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import org.junit.Assert.*
import org.junit.Test

class FirmwareUpdateSessionTest {
    private val image = packageImage("BAPP", "NERF", "ROSE", "STFW")
    private val otherCases = mapOf(
        FirmwareFamily.PRO_2_LIGHTNING to "A2700",
        FirmwareFamily.PRO_2_USBC to "A2968",
        FirmwareFamily.AIRPODS_4 to "A3058",
        FirmwareFamily.AIRPODS_4_ANC to "A3059",
        FirmwareFamily.AIRPODS_5 to "A3530",
        FirmwareFamily.AIRPODS_5_WCC to "A3529",
    )

    private fun packageImage(vararg caseTags: String) = ByteBuffer.allocate(512).apply {
        putInt(3); putInt(44); putInt(capacity())
        putInt(9); putInt(1); putInt(47); putInt(0)
        putLong(0); putInt(44); putInt((caseTags.size + 1) * 40)
        for (tag in listOf("FTAB", *caseTags)) {
            putInt(40); put(tag.toByteArray()); putLong(0); putLong(0)
            putLong(0); putInt(244); putInt(20)
        }
    }.array()

    private fun packageFor(family: FirmwareFamily) = when (family) {
        FirmwareFamily.PRO_2_LIGHTNING -> packageImage("R1FW", "NERF", "STFW")
        FirmwareFamily.PRO_2_USBC -> packageImage("R1FW", "NERF", "STFC")
        FirmwareFamily.AIRPODS_4, FirmwareFamily.AIRPODS_5 -> packageImage("STFW")
        FirmwareFamily.AIRPODS_4_ANC, FirmwareFamily.AIRPODS_5_WCC -> packageImage("STFW", "NERF")
        FirmwareFamily.PRO_3 -> image
    }

    private fun words(vararg values: Int): ByteArray = ByteBuffer.allocate(values.size * 2).apply {
        values.forEach { putShort(it.toShort()) }
    }.array()

    private data class Message(val peer: Int, val type: Int, val body: ByteArray)

    private fun parse(frame: ByteArray): Message {
        val b = ByteBuffer.wrap(frame)
        val outer = b.getShort(8).toInt() and 65535
        if (outer != 0x1b) return Message(0, outer, frame.copyOfRange(14, frame.size))
        return Message(b.getShort(14).toInt(), b.getShort(16).toInt() and 65535, frame.copyOfRange(22, frame.size))
    }

    private inner class Fixture(
        readOnly: Boolean = false,
        caseOnly: Boolean = false,
        packageBytes: ByteArray = image,
        readBatteryHealth: Boolean = false,
        diagnosticsArchive: MticDiagnosticsArchive? = null,
        family: FirmwareFamily = FirmwareFamily.PRO_3,
        personalize: (ByteArray, Int, (ByteArray?) -> Unit) -> Unit = { _, _, done -> done(null) },
    ) {
        val updates = mutableListOf<FirmwareEndpointUpdate>()
        val identities = mutableListOf<FirmwareEndpointIdentity>()
        val batteryHealth = mutableListOf<BatteryHealthReading>()
        val diagnostics = mutableListOf<MticDiagnosticAsset>()
        var rootResets = 0
        val writes = mutableListOf<Message>()
        val retries = mutableListOf<() -> Unit>()
        var caseRouteEnds = 0
        var caseRequests = 0
        var failNextRangeWrite = false
        private var seq = 0
        val session = FirmwareUpdateSession(
            if (readOnly) null else requireNotNull(FirmwareOffer.fromSuperBinary(packageBytes, family)),
            { off, n -> packageBytes.copyOfRange(off.toInt(), off.toInt() + n) },
            { updates.add(it) }, { frame ->
                if (frame.contentEquals(byteArrayOf(4, 0, 4, 0, 0x22, 0))) {
                    caseRequests++
                    false // Case may be absent. Its optional request must not interrupt the UARP session.
                } else {
                    val message = parse(frame)
                    if (message.type == 7 && failNextRangeWrite) {
                        failNextRangeWrite = false
                        false
                    } else writes.add(message)
                }
            }, personalize, { identities.add(it) }, { rootResets++ }, caseOnly = caseOnly,
            onCaseRouteEnded = { caseRouteEnds++ }, scheduleReadRetry = { retries.add(it) },
            onBatteryHealth = if (readBatteryHealth) { reading -> batteryHealth.add(reading) } else null,
            diagnosticsCapture = { diagnosticsArchive?.captureToken },
            onMticDiagnostics = if (diagnosticsArchive != null) { record ->
                diagnostics.add(record)
                diagnosticsArchive.retain(1, record)
            } else null,
            diagnosticsClock = { 1000L + seq },
            family = family,
        ).also { assertTrue(it.start()) }

        fun send(id: Int, type: Int, data: ByteArray = byteArrayOf()) {
            var msg = words(type, data.size, ++seq) + data
            if (id != 0) msg = words(0x1b, msg.size + 2, ++seq, id) + msg
            session.feed(byteArrayOf(4, 0, 4, 0, 79, 0, msg.size.toByte(), (msg.size ushr 8).toByte()) + msg)
        }
        fun identify(id: Int, model: String, protocol: ByteArray, announce: Boolean = true) {
            if (id != 0 && announce) send(0, 0x17, words(id))
            send(id, 0)
            send(id, 2, protocol)
            modelReply(id, model)
        }
        fun modelReply(id: Int, model: String) {
            val prefix = byteArrayOf(0xbc.toByte(), 9, 0x63, 0, 0x21, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 5)
            send(id, 0xffff, prefix + model.toByteArray())
        }
        fun info(id: Int, model: String, build: Int = 0, staged: Int = 0, protocol: ByteArray = words(0, 6, 0),
            activeMajor: Int = 9, activeBranch: Int = if (build > 0) 1 else 0) {
            identify(id, model, protocol)
            version(id, 6, if (staged > 0) 9 else 0, staged)
            version(id, 5, activeMajor, build, activeBranch)
        }
        fun version(id: Int, property: Int, major: Int, build: Int, branch: Int = if (build > 0) 1 else 0) {
            send(id, 4, ByteBuffer.allocate(26).putShort(0).putInt(property).putInt(16)
                .putInt(major).putInt(branch).putInt(build).putInt(0).array())
        }
        fun assetId(id: Int): Int = ByteBuffer.wrap(writes.last { it.peer == id && it.type == 5 }.body).getShort(6).toInt() and 65535
        fun range(peer: Int, assetId: Int, offset: Int, len: Int) = send(peer, 6,
            ByteBuffer.allocate(8).putShort(assetId.toShort()).putInt(offset).putShort(len.toShort()).array())
        fun phase(id: Int) = updates.last { it.endpointId == id }.phase

        fun completeMtic(id: Int, bytes: ByteArray) {
            while (true) {
                val request = writes.last { it.peer == id && it.type in setOf(6, 9) }
                if (request.type == 9) return
                val fields = ByteBuffer.wrap(request.body)
                val offset = fields.getInt(2)
                val requested = fields.getShort(6).toInt() and 0xffff
                send(id, 7, words(0) + request.body + words(requested) + bytes.copyOfRange(offset, offset + requested))
            }
        }
    }

    @Test fun readOnlySessionReportsLaterBudVersionWithoutAnOffer() {
        val f = Fixture(readOnly = true)
        f.identify(0, "A3063", words(0, 6, 0))
        f.version(0, 6, major = 0, build = 0)
        f.version(0, 5, major = 10, build = 123, branch = 2)
        assertEquals("10C123", f.updates.last().active)
        assertFalse(f.writes.any { it.type == 5 })
    }

    @Test fun updatesReadBothBudsAndWaitForTheMatchingCase() {
        for ((family, first, second) in listOf(
            Triple(FirmwareFamily.PRO_2_LIGHTNING, "A2699", "A2698"),
            Triple(FirmwareFamily.PRO_2_USBC, "A3048", "A3047"),
            Triple(FirmwareFamily.AIRPODS_4, "A3050", "A3053"),
            Triple(FirmwareFamily.AIRPODS_4_ANC, "A3056", "A3055"),
            Triple(FirmwareFamily.AIRPODS_5, "A3531", "A3532"),
            Triple(FirmwareFamily.AIRPODS_5_WCC, "A3440", "A3439"),
        )) {
            val bytes = packageFor(family)
            val f = Fixture(readOnly = true, family = family, packageBytes = bytes)
            f.info(0, first, build = 47, protocol = words(0, 5))
            f.info(1, second, build = 34, protocol = words(0, 6))
            assertEquals(listOf("9B47", "9B34"), f.updates.map { it.active })
            assertFalse(f.writes.any { it.type in setOf(5, 7, 0x0a) })
            val offer = requireNotNull(FirmwareOffer.fromSuperBinary(bytes, family))
            assertTrue(f.session.prepareTransfer(offer))
            f.info(0, first, build = 47, protocol = words(0, 5))
            f.info(1, second, build = 34, protocol = words(0, 6))
            f.send(0, 0x17, words(2)) // The case identifies itself after both buds finish.
            assertEquals(1, f.writes.single { it.type == 5 }.peer)
            val id = f.assetId(1)
            f.range(1, id, 244, 20)
            assertTrue(f.updates.last().firmwareDataSent)
            f.send(1, 9, words(id, 1))
            assertEquals(1, f.writes.single { it.type == 0x0a }.peer)
            assertFalse(f.session.allEndpointsFinished)
            f.send(1, 0x0b, words(0, 1))
            assertFalse(f.session.allEndpointsFinished)
            f.info(2, otherCases.getValue(family), build = 47)
            assertEquals(FirmwareUpdatePhase.UP_TO_DATE, f.phase(2))
            assertTrue(f.session.allEndpointsFinished)
            assertEquals(0, f.caseRequests)
        }
    }

    @Test fun sameBuildFromDifferentFamilyCannotPromoteOrResumeTheSession() {
        val family = FirmwareFamily.PRO_2_USBC
        val other = requireNotNull(FirmwareOffer.fromSuperBinary(packageFor(FirmwareFamily.AIRPODS_4), FirmwareFamily.AIRPODS_4))
        val matching = requireNotNull(FirmwareOffer.fromSuperBinary(packageFor(family), family))
        val f = Fixture(readOnly = true, family = family)
        f.info(0, "A3047", build = 34, staged = 47)
        assertFalse(f.session.prepareTransfer(other))
        assertFalse(f.session.prepareTransfer(other, caseOnly = true))
        assertFalse(f.session.prepareTransfer(matching, completedModels = setOf("A3053")))
        assertFalse(f.writes.any { it.type in setOf(5, 7, 0x0a) })
        val resume = FirmwareUpdateSession(other, { _, _ -> null }, {}, { error("Unexpected write") }, family = family)
        assertFalse(resume.start())
        assertTrue(f.session.prepareTransfer(matching))
        f.info(0, "A3048", build = 34, staged = 47)
        assertEquals(0, f.writes.single { it.type == 0x0a }.peer)
    }

    @Test fun mismatchedPeerAndReplacedRootCannotOfferApplyOrServeTheOldImage() {
        val f = Fixture(family = FirmwareFamily.AIRPODS_4)
        f.info(0, "A3050", build = 34)
        val id = f.assetId(0)
        f.writes.clear()
        f.info(1, "A3056", build = 34, staged = 47)
        f.range(1, id, 0, 44)
        f.session.primaryChanged()
        f.info(1, "A3053", build = 34, staged = 47)
        f.info(0, "A3047", build = 34)
        f.range(0, id, 0, 44)
        assertFalse(f.writes.any { it.type in setOf(5, 7, 0x0a) })
        assertEquals(0L, f.session.firmwareBytesSent)
    }

    @Test fun catalogAndRetailIdentifiersCannotActAsLightningBuds() {
        val f = Fixture(family = FirmwareFamily.PRO_2_LIGHTNING)
        f.info(0, "A2618", build = 34, staged = 47)
        f.info(1, "A2698", build = 34)
        f.session.primaryChanged()
        f.info(0, "A2699", build = 47)
        f.info(1, "A2931", build = 34, staged = 47)
        assertEquals(setOf("A2699"), f.updates.map { it.model }.toSet())
        assertFalse(f.writes.any { it.type in setOf(5, 7, 0x0a) })
        assertFalse(f.session.allEndpointsFinished)
    }

    @Test fun otherFamiliesIgnorePro3MticAndWrongCaseEvenWhenModelArrivesLate() {
        val mtic = "4d544943000a000100000009000000000000015c00000000000023460014".hexToByteArray()
        for (family in otherCases.keys) {
            val f = Fixture(family = family, readBatteryHealth = true, packageBytes = packageFor(family))
            f.info(0, family.budModels.first(), build = 47)
            f.send(0, 5, mtic)
            f.send(0, 0x17, words(1))
            f.send(1, 0)
            f.send(1, 2, words(0, 6))
            f.send(1, 5, mtic)
            f.modelReply(1, "A3122")
            f.version(1, 5, 9, 34)
            f.version(1, 6, 9, 47)
            f.send(1, 5, challengeOffer(2, 44))
            assertFalse(f.identities.last().supportsUpdate)
            assertFalse(f.writes.any { it.type in setOf(5, 6, 7, 0x0a, 0x0d) })
            assertEquals(0, f.caseRequests)
        }
    }

    @Test fun caseOnlyOfferUsesTheDiscoveredPeerAndSignsOnlyPro2ChallengesOutsidePro3() {
        val mtic = "4d544943000a000100000009000000000000015c00000000000023460014".hexToByteArray()
        for ((family, model) in otherCases) {
            val bytes = packageFor(family)
            var signedId: Int? = null
            val f = Fixture(readOnly = true, family = family, packageBytes = bytes, readBatteryHealth = true) { _, fw, done ->
                signedId = fw
                done(ByteArray(64))
            }
            f.info(0, family.budModels.first(), build = 34)
            f.info(1, model, build = 34, protocol = words(0, 5))
            assertEquals(model, f.updates.last().model)
            assertEquals("9B34", f.updates.last().active)
            assertTrue(f.writes.none { it.type in setOf(5, 7, 0x0a) })
            assertTrue(f.session.prepareTransfer(requireNotNull(FirmwareOffer.fromSuperBinary(bytes, family)), caseOnly = true))
            f.info(0, family.budModels.first(), build = 34, staged = 47)
            f.info(1, model, build = 34, protocol = words(0, 5))
            assertEquals(1, f.writes.single { it.type == 5 }.peer)
            val fw = f.assetId(1)
            f.range(1, fw, 244, 256)
            assertEquals(206L, f.session.firmwareBytesSent)
            assertTrue(f.updates.last().firmwareDataSent)
            f.send(1, 5, mtic)
            assertFalse(f.writes.any { it.type in setOf(6, 0x0d) })
            assertEquals(0, f.caseRequests)
            f.send(1, 5, challengeOffer(2, 44))
            if (model == "A2700" || model == "A2968") {
                val request = f.writes.single { it.type == 6 }.body
                f.send(1, 7, words(0) + request + words(44) + ByteArray(44))
                assertEquals(fw, signedId)
                val ticket = f.assetId(1)
                assertNotEquals(fw, ticket)
                f.range(1, ticket, 0, 64)
                f.send(1, 9, words(ticket, 1))
            } else {
                assertNull(signedId)
                assertFalse(f.writes.any { it.type in setOf(6, 0x0d) })
            }
            assertFalse(f.writes.any { it.type == 0x0a })
            f.send(1, 9, words(fw, 1))
            assertEquals(1, f.writes.single { it.type == 0x0a }.peer)
            f.send(1, 0x0b, words(0, 1))
            assertTrue(f.session.allEndpointsFinished)
        }
    }

    @Test fun missingImagesOrUnsupportedCaseProtocolCannotApplyEvenWhenStaged() {
        val budOnly = packageImage()
        for ((family, model) in otherCases) {
            val discovery = Fixture(readOnly = true, family = family)
            val incomplete = requireNotNull(FirmwareOffer.fromSuperBinary(budOnly, family))
            assertFalse(discovery.session.prepareTransfer(incomplete, caseOnly = true))
            for ((bytes, protocol) in listOf(budOnly to words(0, 6), packageFor(family) to words(0, 7))) {
                val f = Fixture(family = family, packageBytes = bytes)
                f.info(0, family.budModels.first(), build = 47)
                f.info(1, model, build = 34, staged = 47, protocol = protocol)
                f.send(1, 5, challengeOffer(2, 44))
                assertEquals(FirmwareUpdatePhase.DECLINED, f.phase(1))
                assertTrue(f.writes.none { it.type in setOf(5, 6, 7, 0x0a, 0x0d) })
            }
        }
    }

    @Test fun caseOnlyUpdateOffersALaterReleaseAndReadsItBackAfterReconnect() {
        val laterImage = image.copyOf()
        ByteBuffer.wrap(laterImage).putInt(12, 10).putInt(16, 2).putInt(20, 123)
        val challenge = ByteArray(44) { it.toByte() }
        val ticket = ByteArray(64) { (it + 1).toByte() }
        val f = Fixture(caseOnly = true, packageBytes = laterImage) { received, _, done ->
            assertArrayEquals(challenge, received)
            done(ticket)
        }
        f.info(0, "A3063", 123, activeMajor = 10, activeBranch = 2)
        f.info(2, "A3064", 123, activeMajor = 10, activeBranch = 2)
        f.info(1, "A3122", 47)

        val offer = f.writes.single { it.type == 5 }
        assertEquals(1, offer.peer)
        val body = ByteBuffer.wrap(offer.body)
        assertEquals(listOf(10, 2, 123, 0), List(4) { body.getInt(8 + it * 4) })
        val firmware = f.assetId(1)
        f.range(1, firmware, 244, 20)
        assertTrue(f.updates.last().firmwareDataSent)
        assertEquals(20L, f.session.firmwareBytesSent)
        f.send(1, 5, challengeOffer(2, challenge.size))
        val requested = f.writes.last { it.peer == 1 && it.type == 6 }.body
        f.send(1, 7, words(0) + requested + words(challenge.size) + challenge)
        val signature = f.assetId(1)
        f.range(1, signature, 0, ticket.size)
        assertArrayEquals(ticket, f.writes.last().body.copyOfRange(12, 12 + ticket.size))
        assertEquals(20L, f.session.firmwareBytesSent)
        f.send(1, 9, words(signature, 1))
        f.send(1, 9, words(firmware, 1))
        assertEquals(listOf(1), f.writes.filter { it.type == 0x0a }.map { it.peer })
        f.send(1, 0x0b, words(0, 1))
        assertEquals(FirmwareUpdatePhase.ACCEPTED, f.phase(1))
        assertEquals("9B47", f.updates.last().active)
        assertTrue(f.writes.none { it.peer != 1 && it.type in setOf(5, 7, 0x0a) })
        f.session.close()

        val readback = Fixture(readOnly = true)
        readback.info(0, "A3064", 123, activeMajor = 10, activeBranch = 2)
        readback.info(1, "A3122", 123, activeMajor = 10, activeBranch = 2)
        assertEquals("10C123", readback.updates.last { it.model == "A3122" }.active)
        assertTrue(readback.writes.none { it.type in setOf(5, 7, 0x0a) })
    }

    @Test fun countsWrittenFirmwareBytesIncludingRepeatedRangesAndExcludingFailedWrites() {
        val f = Fixture(caseOnly = true)
        f.info(0, "A3063", 47)
        f.info(1, "A3122")
        val firmware = f.assetId(1)
        f.range(1, firmware, 999, 44)
        assertEquals(0L, f.session.firmwareBytesSent)
        repeat(2) { f.range(1, firmware, 500, 44) }
        assertEquals(24L, f.session.firmwareBytesSent)
        f.failNextRangeWrite = true
        f.range(1, firmware, 44, 44)
        assertTrue(f.session.transportFailed)
        assertEquals(24L, f.session.firmwareBytesSent)
    }

    @Test fun fullUpdateCanServeAnOldBudWithoutApplyingThePendingCaseAgain() {
        val f = Fixture(readOnly = true)
        val offer = requireNotNull(FirmwareOffer.fromSuperBinary(image))
        val case = FirmwareEndpointRecord(active = "8B41", staged = "9B47", target = "9B47",
            phase = FirmwareUpdatePhase.ACCEPTED)
        val request = RequestedUpdate(FirmwareAsset("A3064", "9B47", "", 0, "", null), caseOnly = false)
            .excludingPendingCase(case)
        assertTrue(f.session.prepareTransfer(offer, completedModels = request.completedModels))
        f.info(0, "A3063", 47)
        f.info(1, "A3122", build = 41, staged = 47, activeMajor = 8)
        f.info(2, "A3064", build = 34, activeMajor = 8)

        assertEquals(FirmwareUpdatePhase.DISCOVERED, f.phase(1))
        assertFalse(f.writes.any { it.peer == 1 && (it.type == 5 || it.type == 0x0a) })
        assertTrue(f.writes.any { it.peer == 2 && it.type == 5 })
    }

    @Test fun caseMticMatchesAllTahoeRangeRequestsBeforeTheCasePullsFirmware() {
        val f = Fixture(caseOnly = true)
        f.info(0, "A3064", 47)
        f.info(2, "A3063", 47)
        f.send(0, 0x17, words(1))
        f.send(1, 0)
        f.send(1, 2, words(0, 6, 0))
        val offer = "4d544943000a000100000009000000000000015c00000000000023460014".hexToByteArray()
        f.send(1, 5, offer) // Frame 4861, before the route has identified itself.
        assertFalse(f.writes.any { it.type == 0x0d || it.type == 6 })
        f.send(1, 0xffff, "bc096300210000000000000001000000054133313232".hexToByteArray())
        val ack = f.writes.single { it.type == 0x0d }
        assertEquals(1, ack.peer)
        assertArrayEquals(offer, ack.body)
        assertEquals(1, f.writes.count { it.type == 6 }) // Can start even if version reads are delayed.
        f.version(1, 5, 9, 0)
        f.version(1, 6, 0, 0)
        val firmwareId = f.assetId(1)
        val ranges = requireNotNull(javaClass.getResource("/tahoe-case-mtic-ranges.txt"))
            .readText().lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.toList()
        assertEquals(92, ranges.size)
        for ((index, line) in ranges.withIndex()) {
            val fields = line.split(' ')
            val offset = fields[2].toInt()
            val length = fields[3].toInt()
            val returned = fields[4].toInt()
            val request = ByteBuffer.allocate(8).putShort(1).putInt(offset).putShort(length.toShort()).array()
            val reads = f.writes.filter { it.type == 6 }
            assertEquals("Frame ${fields[0]} must be the only pending read", index + 1, reads.size)
            assertEquals(1, reads.last().peer)
            assertArrayEquals("Frame ${fields[0]}", request, reads.last().body)
            val data = fields.getOrNull(5)?.hexToByteArray() ?: ByteArray(returned)
            assertFalse(f.writes.any { it.type == 9 })
            f.send(1, 7, words(0) + request + words(returned) + data)
        }
        val processed = f.writes.single { it.type == 9 }
        assertEquals(1, processed.peer)
        assertArrayEquals(words(1, 1), processed.body) // Frame 6969.
        f.send(1, 0x0f, processed.body)
        f.range(1, firmwareId, 0, 44) // Frame 7129, independent of MTIC asset 1.
        assertEquals(FirmwareUpdatePhase.TRANSFERRING, f.phase(1))
        assertTrue(f.writes.filter { it.type in setOf(5, 7, 0x0a) }.all { it.peer == 1 })
    }

    @Test fun discoveryAndTransferEachRequestCaseInfoOnceWithoutDependingOnItsReply() {
        for (readOnly in listOf(true, false)) {
            val fixture = Fixture(readOnly = readOnly)
            assertEquals(1, fixture.caseRequests)
            assertFalse(fixture.session.start())
            fixture.info(0, "A3064")
            assertTrue(fixture.updates.any { it.model == "A3064" && it.phase == FirmwareUpdatePhase.DISCOVERED })
            assertEquals(1, fixture.caseRequests)
        }
    }

    @Test fun standardV6NegotiatesModelsAndTransfersLikeTahoesExtendedReply() {
        val f = Fixture()
        f.info(0, "A3063", protocol = words(0, 6))
        f.info(1, "A3122", protocol = words(0, 6))
        assertEquals(listOf(0, 1), f.writes.filter { it.type == 5 }.map { it.peer })
        assertEquals(listOf("A3063", "A3122"), f.identities.filter { it.supportsUpdate }.map { it.model })
    }

    @Test fun v5EarbudOn8B34ReadsVersionsAndServesOnlyAfterInstall() {
        for (readOnly in listOf(true, false)) {
            val f = Fixture(readOnly = readOnly)
            f.info(0, "A3064", build = 34, protocol = words(0, 5), activeMajor = 8)
            assertEquals(FirmwareEndpointIdentity(0, "A3064", 5, true), f.identities.single())
            val discovered = f.updates.single { it.phase == FirmwareUpdatePhase.DISCOVERED }
            assertEquals("8B34", discovered.active)
            assertNull(discovered.staged)
            if (readOnly) {
                f.range(0, 1, 0, 44)
                assertFalse(f.writes.any { it.type in setOf(5, 7, 0x0a) })
            } else {
                val id = f.assetId(0)
                val offer = f.writes.single { it.type == 5 }
                assertEquals(0, offer.peer)
                val offerBody = ByteBuffer.allocate(30).putInt(0).putShort(1).putShort(id.toShort())
                    .putInt(9).putInt(1).putInt(47).putInt(0).putInt(image.size).putShort(5).array()
                assertArrayEquals(offerBody, offer.body)
                f.range(0, id, 0, 44)
                val response = f.writes.last()
                assertEquals(7, response.type)
                val header = words(0, id, 0, 0, 44, 44)
                assertArrayEquals(header + image.copyOfRange(0, 44), response.body)
                assertFalse(f.writes.any { it.type == 0x0a })

                f.send(0, 0x17, words(1))
                val before = f.writes.size
                f.range(1, id, 0, 44)
                assertEquals(before, f.writes.size)
            }
        }
    }

    @Test fun v5CaseCanDeclineItsOfferWithoutReceivingFirmwareOrApply() {
        val f = Fixture()
        f.info(0, "A3064", build = 34, protocol = words(0, 5), activeMajor = 8)
        f.info(1, "A3122", protocol = words(0, 5))
        val id = f.assetId(1)
        f.send(1, 9, words(id, 3)) // Accessory abandoned.
        assertEquals(FirmwareUpdatePhase.DECLINED, f.phase(1))
        f.range(1, id, 0, 44)
        assertFalse(f.writes.any { it.peer == 1 && it.type in setOf(7, 0x0a) })
        assertEquals(FirmwareUpdatePhase.OFFERED, f.phase(0))
    }

    @Test fun downstreamReceiveAcknowledgementFollowsTheParentProtocol() {
        for ((parent, child) in listOf(4 to 6, 5 to 4, 6 to 5)) {
            val f = Fixture(readOnly = true)
            f.info(0, "A3064", protocol = words(0, parent))
            f.info(1, "A3122", protocol = words(0, child))
            val before = f.writes.size
            f.range(1, 123, 0, 44)
            f.range(2, 123, 0, 44)
            val writes = f.writes.drop(before)
            if (parent == 4) {
                assertEquals(listOf(0x1c, 0x1c), writes.map { it.type })
                assertTrue(writes.all { it.peer == 0 })
                assertArrayEquals(words(0, 1), writes[0].body)
                assertArrayEquals(words(0x0c, 2), writes[1].body)
            } else assertTrue(writes.isEmpty())
        }
    }

    @Test fun otherSuccessfulVersionsCanBeIdentifiedWithoutOfferingOrApplying() {
        for (protocol in listOf(words(0, 4), words(0, 7), words(0, 5, 0), words(0, 5, 1), words(0, 6, 1))) {
            val f = Fixture()
            f.info(0, "A3064", staged = 47, protocol = protocol)
            f.info(1, "A3122")
            assertFalse(f.identities.first().supportsUpdate)
            assertEquals("9A0", f.updates.first().active)
            assertFalse(f.writes.any { it.type == 5 || it.type == 0x0a })
        }
        val unknown = Fixture()
        unknown.info(0, "A3048", protocol = words(0, 6))
        assertEquals(FirmwareEndpointIdentity(0, "A3048", 6, false), unknown.identities.single())
        assertTrue(unknown.updates.isEmpty())
        assertFalse(unknown.writes.any { it.type == 3 })
        val diagnostic = Fixture(readOnly = true)
        diagnostic.info(0, "A3048")
        assertEquals(listOf(5, 6), diagnostic.writes.filter { it.type == 3 }.map { ByteBuffer.wrap(it.body).int })
        assertTrue(diagnostic.updates.isEmpty())
    }

    @Test fun unsuccessfulOrUnsolicitedNegotiationDoesNotStartModelDiscovery() {
        val f = Fixture(readOnly = true)
        f.send(0, 2, words(0, 6))
        f.send(0, 0)
        f.send(0, 2, words(2, 6))
        f.send(0, 2, words(0, 6))
        f.retries.single().invoke()
        assertEquals(listOf(0, 1), f.writes.map { it.type })
    }

    @Test fun readOnlyRetryRepeatsOnlyTheOutstandingDiscoveryStepOnce() {
        val f = Fixture(readOnly = true)
        f.send(0, 0)
        f.send(0, 2, words(0, 6))
        f.retries.single().invoke()
        f.retries.single().invoke()
        assertEquals(listOf(0, 1, 0xffff, 0xffff), f.writes.map { it.type })

        val transfer = Fixture()
        transfer.info(0, "A3064")
        val previous = transfer.writes.size
        transfer.retries.single().invoke()
        assertEquals(previous, transfer.writes.size)
    }

    @Test fun refreshKeepsDownstreamRoutesAndReadsActiveBeforeOptionalStagedVersion() {
        val f = Fixture(readOnly = true)
        f.info(0, "A3063")
        f.info(1, "A3064")
        f.info(2, "A3122")
        val oldRetries = f.retries.toList()
        f.writes.clear()
        f.updates.clear()
        assertTrue(f.session.refreshVersions { true })
        assertEquals(listOf(0, 0, 1, 1, 2, 2), f.writes.filter { it.type == 3 }.map { it.peer })
        assertEquals(2, f.caseRequests)
        val beforeStaleRetries = f.writes.size
        oldRetries.forEach { it() }
        assertEquals(beforeStaleRetries, f.writes.size)
        for (peer in 0..2) f.version(peer, 5, 9, 47)
        assertEquals(listOf("A3063", "A3064", "A3122"), f.updates.map { it.model })
        assertTrue(f.updates.all { it.active == "9B47" && it.staged == null })
        f.version(1, 6, 9, 48)
        assertEquals("9B48", f.updates.last().staged)
        assertFalse(f.writes.any { it.type in setOf(5, 0x0a) })
        f.send(0, 0x19, words(2))
        assertEquals(1, f.caseRouteEnds)
    }

    @Test fun twoSyncRepliesBeforeNegotiationAfterARetryDoNotInvalidateTheRoute() {
        val f = Fixture(readOnly = true)
        f.retries.single().invoke()
        f.send(0, 0)
        f.send(0, 0)
        assertEquals(0, f.rootResets)
        assertEquals(listOf(0, 0, 1, 1), f.writes.map { it.type })
        f.send(0, 2, words(0, 6))
        f.send(0, 0)
        assertEquals(1, f.rootResets)
    }

    @Test fun handoffDuringInstallRetriesNewRootOnceAndStillRequiresStagedRead() {
        val f = Fixture()
        f.info(0, "A3063")
        val stale = f.retries.single()
        f.session.primaryChanged()
        f.writes.clear()
        stale()
        assertTrue(f.writes.isEmpty())
        val retry = f.retries.last()
        retry()
        retry()
        assertEquals(listOf(0), f.writes.map { it.type })
        f.identify(0, "A3064", words(0, 6))
        f.version(0, 5, 8, 34)
        assertFalse(f.writes.any { it.type in setOf(5, 0x0a) })
        f.version(0, 6, 0, 0)
        assertEquals(FirmwareUpdatePhase.OFFERED, f.phase(0))
    }

    @Test fun aNewRootSyncRetiresItsIdentityAndDownstreamRoutes() {
        val f = Fixture(readOnly = true)
        f.info(0, "A3063")
        f.info(1, "A3122")
        val observations = f.updates.size
        f.send(0, 0)
        assertEquals(1, f.rootResets)
        assertEquals(0, f.writes.last().type)
        f.send(1, 2, words(0, 6))
        assertArrayEquals(words(0x0c, 1), f.writes.last().body)
        f.send(0, 2, words(0, 6)) // delayed reply before the new Sync
        assertEquals(observations, f.updates.size)
        f.info(0, "A3064")
        assertEquals("A3064", f.updates.last().model)
        assertFalse(f.session.transportFailed)

        val applying = Fixture()
        applying.info(0, "A3063", staged = 47)
        val writes = applying.writes.size
        applying.send(0, 0)
        applying.info(0, "A3063", staged = 47)
        assertEquals(1, applying.rootResets)
        assertFalse(applying.session.transportFailed)
        assertTrue(applying.writes.drop(writes).none { it.type in setOf(5, 0x0a) })
    }

    @Test fun deferredBudsOn8B34AreNotServedAgainAfterTheirPrimaryRoleChanges() {
        val f = Fixture()
        fun identifyBud(model: String) = f.info(0, model, 34, protocol = words(0, 5), activeMajor = 8)
        fun finishBud(): Int {
            val id = f.assetId(0)
            f.range(0, id, 244, 20)
            f.send(0, 9, words(id, 1))
            f.send(0, 0x0b, words(0, 6))
            assertEquals(FirmwareUpdatePhase.DEFERRED, f.phase(0))
            return id
        }
        identifyBud("A3063")
        val old = finishBud()
        f.send(0, 0) // The next message in the friend's trace was a new root Sync.
        val rediscover = f.writes.size
        f.range(0, old, 0, 44)
        f.send(0, 9, words(old, 1))
        assertEquals(rediscover, f.writes.size)

        identifyBud("A3064")
        assertNotEquals(old, finishBud())
        f.session.primaryChanged()
        val before = f.writes.size
        identifyBud("A3063")
        f.info(2, "A3064", 34, protocol = words(0, 5), activeMajor = 8)
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        assertEquals(listOf(1), f.writes.drop(before).filter { it.type == 5 }.map { it.peer })
        assertTrue(f.writes.drop(before).none { it.type == 0x0a })
        assertFalse(f.session.allEndpointsFinished)
        val caseAsset = f.assetId(1)
        f.range(1, caseAsset, 244, 20)
        f.send(1, 9, words(caseAsset, 1))
        f.send(1, 0x0b, words(0, 1))
        assertTrue(f.session.allEndpointsFinished)
    }

    @Test fun caseOnlyRequiresSupportedRootAndCaseAndNeverWritesToEitherBud() {
        for (root in listOf("A3063", "A3064", "A3048", "A3122")) {
            val f = Fixture(caseOnly = true)
            val supported = root == "A3063" || root == "A3064"
            val other = if (root == "A3063") "A3064" else "A3063"
            f.info(0, root, 34, staged = 47, protocol = words(0, 5), activeMajor = 8)
            f.info(2, other, 34, protocol = words(0, 5), activeMajor = 8)
            f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
            val offers = f.writes.filter { it.type == 5 }
            assertEquals(if (supported) listOf(1) else emptyList(), offers.map { it.peer })
            assertTrue(f.writes.none { it.type == 0x0a })
            if (supported) {
                val id = f.assetId(1)
                val before = f.writes.size
                for (bud in listOf(0, 2)) {
                    f.range(bud, id, 0, 44)
                    f.send(bud, 9, words(id, 1))
                }
                assertTrue(f.writes.drop(before).none { it.type in setOf(5, 7, 0x0a) })
                f.range(1, id, 34, 30)
                assertArrayEquals(image.copyOfRange(34, 64), f.writes.last().body.copyOfRange(12, 42))
                f.range(1, id, 244, 20)
                f.send(1, 9, words(id, 1))
                assertEquals(listOf(1), f.writes.filter { it.type == 0x0a }.map { it.peer })
            }
        }
        val readback = Fixture(readOnly = true, caseOnly = true)
        readback.info(0, "A3063", 34, activeMajor = 8)
        readback.info(1, "A3122", 41, staged = 47, activeMajor = 8)
        assertTrue(readback.writes.none { it.type in setOf(5, 7, 0x0a) })
    }

    private fun caseMticOffer(size: Int = 9030, parts: Int = 20) =
        ByteBuffer.allocate(30).putInt(0x4d544943).putShort(10).putShort(1)
            .putInt(8).putInt(1).putInt(41).putInt(0).putInt(size).putShort(parts.toShort()).array()

    private fun batteryMtic(model: String, budSide: Int): ByteArray {
        val case = model == "A3122"
        val payloadOffset = 109
        val payloadLength = if (case) 962 else 1015
        val event = if (case) 0x80001 else 0x90000
        val size = payloadOffset + payloadLength
        return ByteBuffer.allocate(size).apply {
            for (field in listOf(2, 44, size, 8, 1, 41, 0, 84, 0, 44, 40)) putInt(field)
            for (field in listOf(40, 0x4d544943, 0, 0, 0, 0, 84, 25, payloadOffset, payloadLength)) putInt(field)
            putInt(0x20158200); putInt(5); put(model.toByteArray())
            putInt(0x20158201); putInt(4); putInt(event)
            order(ByteOrder.LITTLE_ENDIAN)
            if (!case) put(payloadOffset + 0x35, budSide.toByte())
            putShort(payloadOffset + if (case) 0x5d else 0x85, 23)
            putShort(payloadOffset + if (case) 0x69 else 0x91, 48)
        }.array()
    }

    @Test fun batteryHealthReadsAllPairedComponentsWithoutSendingFirmware() {
        val f = Fixture(readOnly = true, readBatteryHealth = true)
        f.send(0, 0)
        f.send(0, 2, words(0, 6, 0))
        val firstBud = batteryMtic("A3064", 1)
        f.send(0, 5, caseMticOffer(firstBud.size, 1))
        assertTrue(f.writes.none { it.type == 0x0d })
        f.modelReply(0, "A3063")
        f.identify(1, "A3122", words(0, 6, 0))
        f.identify(2, "A3064", words(0, 6, 0))
        val payloads = listOf(firstBud, batteryMtic("A3122", 0), batteryMtic("A3064", 2))
        for ((peer, bytes) in payloads.withIndex()) {
            if (peer != 0) f.send(peer, 5, caseMticOffer(bytes.size, 1))
            val initial = f.batteryHealth.size
            fun lastExchange() = f.writes.last { it.peer == peer && it.type in setOf(6, 9) }
            while (lastExchange().type == 6) {
                val request = lastExchange()
                val fields = ByteBuffer.wrap(request.body)
                val offset = fields.getInt(2)
                val length = fields.getShort(6).toInt() and 0xffff
                assertEquals(initial, f.batteryHealth.size)
                f.send(peer, 7, words(0) + request.body + words(length) + bytes.copyOfRange(offset, offset + length))
            }
            val processed = lastExchange()
            assertEquals(9, processed.type)
            assertArrayEquals(words(1, 1), processed.body)
            f.send(peer, 0x0f, processed.body)
        }
        assertEquals(listOf("A3064", "A3122", "A3064"), f.batteryHealth.map { it.model })
        assertEquals(listOf(23, 23, 23), f.batteryHealth.map { it.cycleCount })
        assertEquals(listOf(480, 480, 480), f.batteryHealth.map { it.capacityDeciMah })
        assertTrue(f.writes.none { it.type in setOf(5, 7, 0x0a) })
    }

    @Test fun optedInDiagnosticsUseTheExistingPassiveSessionAndPublishOnlyAfterValidation() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        val f = Fixture(readOnly = true, readBatteryHealth = true, diagnosticsArchive = archive)
        f.info(0, "A3063", 47)
        val source = MticDiagnosticTestData.asset(listOf(MticDiagnosticTestData.audio(),
            MticDiagnosticTestData.Row(byteArrayOf(7, 8), byteArrayOf(9, 10))))
        f.send(0, 5, source.offer)
        assertTrue(f.diagnostics.isEmpty())
        // An unrelated range cannot advance or publish the current transfer.
        val first = f.writes.last { it.type == 6 }
        val wrong = first.body.copyOf().also { ByteBuffer.wrap(it).putInt(2, 1) }
        f.send(0, 7, words(0) + wrong + words(44) + source.bytes.copyOfRange(0, 44))
        assertTrue(f.diagnostics.isEmpty())
        assertSame(first, f.writes.last())
        f.completeMtic(0, source.bytes)
        assertEquals(1, f.diagnostics.size)
        val record = f.diagnostics.single()
        assertEquals("A3063", record.peerModel)
        assertEquals("9B47", record.activeFirmware)
        assertTrue(record.completedAtMillis >= record.offeredAtMillis)
        assertEquals(1, record.audioRecordCount)
        assertEquals(2, record.rows.size)
        assertEquals(1, archive.state.value.audioRecordCount)
        // Re-announcement retries protocol status, not diagnostic publication.
        f.send(0, 5, source.offer)
        assertEquals(1, f.diagnostics.size)
        assertTrue(f.writes.none { it.type in setOf(5, 0x11, 0x0a) })
    }

    @Test fun passiveCaseChargeReportSurvivesActiveVersionReplyDeferredUntilAfterMtic() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        val f = Fixture(readOnly = true, readBatteryHealth = true, diagnosticsArchive = archive)
        f.info(0, "A3063", 47)
        f.identify(1, "A3122", words(0, 5))
        f.version(1, 6, 0, 0)
        val payload = ByteBuffer.allocate(61).order(ByteOrder.LITTLE_ENDIAN).apply {
            position(0x15)
            put("9B47".toByteArray())
            putInt(0x25, 0xf0001).put(0x29, 3).put(0x2a, 21).put(0x2b, 91).putShort(0x2f, 270)
        }
        val row = MticDiagnosticTestData.Row(MticDiagnosticTestData.metadata(0xf0001, "A3122"), payload.array())
        val source = MticDiagnosticTestData.asset(listOf(row))
        f.send(1, 5, source.offer)
        f.completeMtic(1, source.bytes)
        assertNull(f.diagnostics.single().activeFirmware)
        val report = archive.state.value.reports.single()
        assertEquals(MticValues.Charge(3, 270, MticValues.Levels(21, 91), null, null), report.report.values)
        val beforeAck = f.writes.size
        f.send(1, 0x0f, words(1, 1))
        assertArrayEquals(words(0, 5), f.writes.drop(beforeAck).single { it.peer == 1 && it.type == 3 }.body)
        f.version(1, 5, 9, 47)
        assertEquals("9B47", f.updates.last { it.endpointId == 1 }.active)
        assertEquals(listOf(report), archive.state.value.reports)
        assertTrue(f.writes.none { it.type in setOf(5, 7, 0x0a) })
    }

    @Test fun optOutDuringTransferKeepsBatteryReadingsAndDiscardsRawStaging() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        val f = Fixture(readOnly = true, readBatteryHealth = true, diagnosticsArchive = archive)
        f.info(0, "A3064", 47)
        val bytes = batteryMtic("A3064", 1)
        f.send(0, 5, caseMticOffer(bytes.size, 1))
        val headerRequest = f.writes.last { it.type == 6 }
        f.send(0, 7, words(0) + headerRequest.body + words(44) + bytes.copyOfRange(0, 44))
        archive.setEnabled(false)
        archive.setEnabled(true) // A new opt-in must not revive the old collector.
        f.completeMtic(0, bytes)
        assertEquals(23, f.batteryHealth.single().cycleCount)
        assertTrue(f.diagnostics.isEmpty())
        assertTrue(archive.state.value.assets.isEmpty())
    }

    @Test fun disconnectAndRootReplacementCannotPublishAnIncompleteOldAsset() {
        for (close in listOf(true, false)) {
            val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
            val f = Fixture(readOnly = true, readBatteryHealth = true, diagnosticsArchive = archive)
            f.info(0, "A3064", 47)
            val source = MticDiagnosticTestData.asset(listOf(MticDiagnosticTestData.audio()))
            f.send(0, 5, source.offer)
            val request = f.writes.last { it.type == 6 }
            if (close) { f.session.close(); archive.retireSession(1) }
            else { f.session.primaryChanged(); f.info(0, "A3063", 47) }
            f.send(0, 7, words(0) + request.body + words(44) + source.bytes.copyOfRange(0, 44))
            assertTrue(f.diagnostics.isEmpty())
            assertTrue(archive.state.value.assets.isEmpty())
            if (!close) {
                f.send(0, 5, source.offer)
                f.completeMtic(0, source.bytes)
                assertEquals(1L, f.diagnostics.single().routeGeneration)
                assertEquals(2L, f.diagnostics.single().sequence)
            }
        }
    }

    @Test fun malformedAssetNeverPublishesEvenAfterAnEarlierValidAudioRow() {
        val archive = MticDiagnosticsArchive().apply { setEnabled(true) }
        val f = Fixture(readOnly = true, readBatteryHealth = true, diagnosticsArchive = archive)
        f.info(0, "A3064", 47)
        val source = MticDiagnosticTestData.asset(List(2) { MticDiagnosticTestData.audio() })
        ByteBuffer.wrap(source.bytes).putInt(84 + 32, 124)
        f.send(0, 5, source.offer)
        f.completeMtic(0, source.bytes)
        assertArrayEquals(words(1, 2), f.writes.last { it.type == 9 }.body)
        assertTrue(f.diagnostics.isEmpty())
        assertTrue(archive.state.value.assets.isEmpty())
    }

    @Test fun stalledPassiveMticYieldsToANewAssetOnTheSamePeer() {
        val f = Fixture(readOnly = true, readBatteryHealth = true)
        f.info(0, "A3064", 47)
        val payload = batteryMtic("A3064", 1)
        f.send(0, 5, caseMticOffer(payload.size, 1))
        val firstRange = f.writes.last()
        f.retries.last()()
        assertArrayEquals(words(1, 2), f.writes.last().body)
        val newOffer = caseMticOffer(payload.size, 1)
        ByteBuffer.wrap(newOffer).putShort(6, 2)
        f.send(0, 5, newOffer)
        val nextRange = f.writes.last()
        assertEquals(6, nextRange.type)
        assertArrayEquals(words(2, 0, 0, 44), nextRange.body)
        f.send(0, 7, words(0) + firstRange.body + words(44) + payload.copyOfRange(0, 44))
        assertSame(nextRange, f.writes.last())
        assertTrue(f.batteryHealth.isEmpty())
    }

    @Test fun v5CaseCanFinishASmallTwoPartMticWhileItsVersionsAreOutstanding() {
        val f = Fixture(caseOnly = true)
        f.info(0, "A3064", 47)
        f.info(2, "A3063", 47)
        f.identify(1, "A3122", words(0, 5))
        // Only size and part count were logged by the friend's tester; the internal layout here is synthetic.
        val bytes = ByteBuffer.allocate(290).apply {
            for (field in listOf(2, 44, 290, 8, 1, 41, 0, 124, 0, 44, 80)) putInt(field)
            for (fields in listOf(listOf(124, 25, 174, 60), listOf(149, 25, 234, 56))) {
                putInt(40); putInt(0x44415441); putLong(0); putLong(0)
                fields.forEach { putInt(it) }
            }
        }.array()
        val offer = caseMticOffer(bytes.size, 2)
        repeat(2) { f.send(1, 5, offer) }
        assertEquals(1, f.writes.count { it.type == 6 })
        fun reply(offset: Int, requested: Int, returned: Int = requested) {
            val request = f.writes.last { it.type == 6 }
            assertEquals(1, request.peer)
            assertArrayEquals(words(1, 0, offset, requested), request.body)
            assertTrue(f.writes.none { it.type == 9 })
            f.send(1, 7, words(0) + request.body + words(returned) + bytes.copyOfRange(offset, offset + returned))
        }
        f.send(1, 8, words(1)) // The first read is already in flight.
        repeat(2) { reply(0, 44, 17) } // Late duplicate while paused.
        assertEquals(1, f.writes.count { it.type == 6 })
        f.send(1, 8, words(2))
        reply(17, 27)
        reply(44, 40, 11)
        reply(55, 29)
        for ((offset, length) in listOf(124 to 25, 174 to 60, 84 to 40, 149 to 25, 234 to 56)) reply(offset, length)
        val processed = f.writes.single { it.type == 9 }
        assertEquals(1, processed.peer)
        assertArrayEquals(words(1, 1), processed.body)
        assertTrue(f.writes.none { it.type in setOf(5, 7, 0x0a) })
        f.version(1, 6, 0, 0)
        val beforeAck = f.writes.size
        f.send(1, 0x0f, processed.body)
        assertArrayEquals(words(0, 5), f.writes.drop(beforeAck).single { it.peer == 1 && it.type == 3 }.body)
        f.version(1, 5, 8, 41)
        assertEquals(listOf(1), f.writes.filter { it.type == 5 }.map { it.peer })
    }

    @Test fun anInvalidMticNeverReadsBeyondTheOfferOrAbortsTheCaseFirmware() {
        for (invalidResponseSize in listOf(44, 45)) {
            val f = Fixture(caseOnly = true)
            f.info(0, "A3064", 47)
            f.identify(1, "A3122", words(0, 5))
            val before = f.writes.size
            f.send(1, 5, caseMticOffer(290, 8)) // The announced descriptor table would exceed the asset.
            assertEquals(before, f.writes.size)
            f.send(1, 5, caseMticOffer(290, 2))
            val request = f.writes.single { it.type == 6 }.body
            val bytes = ByteBuffer.allocate(invalidResponseSize).apply {
                for (field in listOf(2, 44, 290, 8, 1, 41, 0, Int.MAX_VALUE, 20, 44, 80)) putInt(field)
            }.array()
            f.send(1, 7, words(0) + request + words(bytes.size) + bytes)
            assertEquals(1, f.writes.count { it.type == 6 })
            assertArrayEquals(words(1, 2), f.writes.single { it.type == 9 }.body)
            f.version(1, 5, 8, 41)
            f.version(1, 6, 0, 0)
            assertEquals(listOf(1), f.writes.filter { it.type == 5 }.map { it.peer })
        }
    }

    @Test fun caseMticAnnouncedDuringDiscoveryIsReadOnlyAfterInstallAndFreshIdentification() {
        val f = Fixture(readOnly = true)
        f.info(0, "A3064", 47)
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        f.send(1, 5, caseMticOffer())
        assertTrue(f.writes.none { it.type in setOf(0x0d, 6, 5) })

        val before = f.writes.size
        assertTrue(f.session.prepareTransfer(requireNotNull(FirmwareOffer.fromSuperBinary(image)), caseOnly = true))
        fun newWrites() = f.writes.drop(before)
        assertTrue(newWrites().any { it.peer == 0 && it.type == 0xffff })
        f.modelReply(0, "A3064")
        f.version(0, 5, 9, 47)
        f.version(0, 6, 0, 0)
        assertTrue(newWrites().any { it.peer == 1 && it.type == 0xffff })
        assertTrue(newWrites().none { it.type in setOf(0x0d, 6, 5) })
        f.modelReply(1, "A3122")
        f.version(1, 5, 8, 41)
        f.version(1, 6, 0, 0)
        val writes = newWrites()
        assertTrue(writes.none { it.type == 0 })
        assertArrayEquals(caseMticOffer(), writes.single { it.peer == 1 && it.type == 0x0d }.body)
        assertArrayEquals(words(1, 0, 0, 44), writes.single { it.peer == 1 && it.type == 6 }.body)
        assertEquals(listOf(1), writes.filter { it.type == 5 }.map { it.peer })
        for (peer in listOf(0, 1)) {
            assertEquals(setOf(5, 6), writes.filter { it.peer == peer && it.type == 3 }
                .map { ByteBuffer.wrap(it.body).int }.toSet())
        }
    }

    @Test fun oldCaseMticAndFirmwareRequestsCannotFollowARouteReassignedToABud() {
        val f = Fixture(caseOnly = true)
        f.info(0, "A3064", 47)
        f.info(2, "A3063", 47)
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        val oldFirmware = f.assetId(1)
        // Tahoe's MTIC layout (frames 4861 and 5009), using the friend's case version.
        val header = ByteBuffer.allocate(44).apply {
            for (field in listOf(2, 44, 9030, 8, 1, 41, 0, 844, 0, 44, 800)) putInt(field)
        }.array()
        f.send(1, 5, caseMticOffer())
        val request = f.writes.last { it.peer == 1 && it.type == 6 }.body
        assertArrayEquals(words(1, 0, 0, header.size), request)

        f.session.primaryChanged()
        f.info(0, "A3063", 47)
        f.info(1, "A3064", 47)
        val before = f.writes.size
        f.send(1, 7, words(0) + request + words(header.size) + header)
        f.range(1, oldFirmware, 0, 44)
        f.send(1, 9, words(oldFirmware, 1))
        assertEquals(before, f.writes.size)

        f.info(2, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        f.range(2, f.assetId(2), 0, 44)
        assertEquals(listOf(1, 2), f.writes.filter { it.type == 5 }.map { it.peer })
        assertEquals(listOf(2), f.writes.filter { it.type == 7 }.map { it.peer })
        assertTrue(f.writes.none { it.type == 0x0a })
    }

    @Test fun aDifferentPrimaryDuringInstallDropsTheCaseAnnouncementFromDiscovery() {
        val f = Fixture(readOnly = true)
        f.info(0, "A3064", 47)
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        f.send(1, 5, caseMticOffer())
        assertTrue(f.session.prepareTransfer(requireNotNull(FirmwareOffer.fromSuperBinary(image)), caseOnly = true))
        f.modelReply(1, "A3122")
        f.modelReply(0, "A3063")
        assertEquals(1, f.rootResets)
        f.info(0, "A3063", 47)
        f.info(1, "A3064", 47)
        assertFalse(f.writes.any { it.type in setOf(0x0d, 6, 5) })
    }

    @Test fun retiredCaseSigningCallbackCannotCrossAPrimaryChangeAndReusedRoute() {
        var oldSignature: ((ByteArray?) -> Unit)? = null
        val f = Fixture(caseOnly = true) { _, _, done -> oldSignature = done }
        f.info(0, "A3063", 34, protocol = words(0, 5), activeMajor = 8)
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        val old = f.assetId(1)
        f.range(1, old, 0, 44)
        f.send(1, 5, challengeOffer(2, 44))
        val req = f.writes.last { it.type == 6 }.body
        f.send(1, 7, words(0) + req + words(44) + ByteArray(44))
        assertNotNull(oldSignature)

        f.session.primaryChanged()
        val before = f.writes.size
        f.identify(0, "A3064", words(0, 5))
        f.version(0, 5, 8, 34)
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        oldSignature!!(ByteArray(64))
        f.range(1, old, 0, 44)
        assertTrue(f.writes.drop(before).none { it.type in setOf(5, 7, 0x0a) })
        f.version(0, 6, 0, 0)
        assertEquals(listOf(1), f.writes.drop(before).filter { it.type == 5 }.map { it.peer })
        val fresh = f.assetId(1)
        assertNotEquals(old, fresh)
        f.range(1, fresh, 0, 44)
        assertArrayEquals(image.copyOfRange(0, 44), f.writes.last().body.copyOfRange(12, 56))
    }

    @Test fun installRechecksAnAlreadyReachableCaseWithoutASecondAnnouncement() {
        val f = Fixture(readOnly = true)
        val v5 = words(0, 5)
        f.info(0, "A3063", 34, protocol = v5, activeMajor = 8)
        f.info(1, "A3122", 41, protocol = v5, activeMajor = 8)
        f.send(0, 0x17, words(2))
        f.send(0, 0x19, words(2))
        val before = f.writes.size
        val offer = requireNotNull(FirmwareOffer.fromSuperBinary(image))
        assertTrue(f.session.prepareTransfer(offer, caseOnly = true))
        assertFalse(f.session.prepareTransfer(offer, caseOnly = true))
        f.info(0, "A3063", 34, protocol = v5, activeMajor = 8)
        assertTrue(f.writes.drop(before).any { it.peer == 1 && it.type == 0 })
        assertFalse(f.writes.drop(before).any { it.peer == 2 || it.type in setOf(5, 0x0a) })
        f.range(1, 123, 0, 44)
        f.identify(1, "A3122", v5, announce = false)
        f.version(1, 5, 8, 41)
        assertTrue(f.writes.drop(before).none { it.type in setOf(5, 7, 0x0a) })
        f.version(1, 6, 0, 0)
        assertEquals(listOf(1), f.writes.drop(before).filter { it.type == 5 }.map { it.peer })
        f.range(1, f.assetId(1), 0, 44)
        assertArrayEquals(image.copyOfRange(0, 44), f.writes.last().body.copyOfRange(12, 56))
    }

    @Test fun afterAReconnectPreviouslyDeferredBudsMayBeReadButNotOfferedAgain() {
        val f = Fixture(readOnly = true)
        f.info(0, "A3064", 34, protocol = words(0, 5), activeMajor = 8)
        val offer = requireNotNull(FirmwareOffer.fromSuperBinary(image))
        assertTrue(f.session.prepareTransfer(offer, completedModels = setOf("A3063", "A3064")))
        f.info(0, "A3064", 34, protocol = words(0, 5), activeMajor = 8)
        f.info(2, "A3063", 34, staged = 47, protocol = words(0, 5), activeMajor = 8)
        assertTrue(f.writes.none { it.type in setOf(5, 7, 0x0a) })
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        assertEquals(listOf(1), f.writes.filter { it.type == 5 }.map { it.peer })
    }

    @Test fun roleChangeWhilePreparingDropsTheOldAnnouncement() {
        val f = Fixture(readOnly = true)
        val v5 = words(0, 5)
        f.info(0, "A3063", 34, protocol = v5, activeMajor = 8)
        f.info(1, "A3122", 41, protocol = v5, activeMajor = 8)
        assertTrue(f.session.prepareTransfer(requireNotNull(FirmwareOffer.fromSuperBinary(image)), caseOnly = true))
        val before = f.writes.size
        f.info(0, "A3064", 34, protocol = v5, activeMajor = 8)
        assertFalse(f.writes.drop(before).any { it.peer == 1 })
        f.info(1, "A3063", 34, protocol = v5, activeMajor = 8)
        assertTrue(f.writes.none { it.type in setOf(5, 7, 0x0a) })
        f.info(2, "A3122", 41, protocol = v5, activeMajor = 8)
        assertEquals(listOf(2), f.writes.filter { it.type == 5 }.map { it.peer })
    }

    @Test fun stalledCaseReannouncementRechecksOnlyThatRouteAndRejectsRetiredRequests() {
        val f = Fixture(caseOnly = true)
        f.info(0, "A3063", 47)
        f.info(2, "A3064", 47)
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        val old = f.assetId(1)
        val offered = f.writes.last { it.type == 5 }.body
        f.send(1, 0x0d, offered.copyOf().apply { this[24] = 1 })
        assertFalse(f.updates.last().firmwareOfferAcknowledged)
        f.send(1, 0x0d, offered)
        assertTrue(f.updates.last().firmwareOfferAcknowledged)
        for (offset in listOf(0, 44, 84, 124, 164, 204)) f.range(1, old, offset, if (offset == 0) 44 else 40)
        assertTrue(f.updates.last().firmwareRangeSent)
        assertFalse(f.updates.last().firmwareDataSent)
        f.send(0, 0x17, words(1))
        val wait = f.retries.last()
        val count = f.retries.size
        f.send(0, 0x17, words(1))
        assertEquals(count, f.retries.size)
        wait()
        assertEquals(FirmwareUpdatePhase.INTERRUPTED, f.phase(1))
        assertEquals(1, f.writes.last().peer)
        assertEquals(0, f.writes.last().type)
        assertEquals(0, f.rootResets)
        f.writes.clear()
        f.range(1, old, 244, 10)
        assertTrue(f.writes.isEmpty())
        f.info(1, "A3064", 47) // A reused route must be freshly identified.
        assertFalse(f.writes.any { it.type == 5 || it.type == 10 })
    }

    @Test fun reidentifiedCaseCanResumeTwiceOnSameRouteWithoutReusingAnOffer() {
        val f = Fixture(caseOnly = true)
        f.info(0, "A3063", 47)
        f.info(1, "A3122", 41, activeMajor = 8)
        repeat(2) {
            val old = f.assetId(1)
            f.range(1, old, 0, 44)
            f.send(0, 0x17, words(1))
            f.retries.last().invoke()
            f.info(1, "A3122", 41, activeMajor = 8)
            assertNotEquals(old, f.assetId(1))
        }
        val count = f.retries.size
        f.send(0, 0x17, words(1))
        assertEquals(count, f.retries.size)
        assertEquals(2, f.caseRouteEnds)
        f.range(1, f.assetId(1), 244, 5)
        assertTrue(f.updates.last().firmwareDataSent)
        assertFalse(f.writes.any { it.type == 10 })
    }

    @Test fun healthyCaseTrafficAndAnOutstandingApplySurviveDuplicateAnnouncements() {
        val f = Fixture(caseOnly = true)
        f.info(0, "A3063", 47)
        f.info(1, "A3122", 41, activeMajor = 8)
        val id = f.assetId(1)
        f.send(0, 0x17, words(1))
        val probation = f.retries.last()
        f.range(1, id, 0, 44)
        probation()
        assertEquals(0, f.caseRouteEnds)
        val retries = f.retries.size
        f.range(1, id, 244, 5)
        f.send(0, 0x17, words(1))
        assertEquals(retries, f.retries.size)
        f.send(1, 9, words(id, 1))
        f.send(0, 0x17, words(1))
        assertEquals(retries, f.retries.size)
        assertEquals(1, f.writes.count { it.type == 10 })
        f.send(1, 0x0b, words(0, 6))
        assertEquals(FirmwareUpdatePhase.DEFERRED, f.phase(1))
    }

    @Test fun unansweredDownstreamDiscoveryHasThreeRetriesAndNoTimerActivity() {
        val f = Fixture(caseOnly = true)
        f.info(0, "A3063", 47)
        val before = f.session.lastActivitySerial
        f.send(0, 0x17, words(1))
        val afterAnnouncement = f.session.lastActivitySerial
        assertTrue(afterAnnouncement > before)
        repeat(3) { f.retries.last().invoke() }
        val last = f.retries.last()
        last()
        f.send(0, 0x17, words(1))
        assertEquals(afterAnnouncement, f.session.lastActivitySerial)
        assertEquals(4, f.writes.count { it.peer == 1 && it.type == 0 })
        f.send(0, 0x19, words(1))
        assertTrue(f.session.lastActivitySerial > afterAnnouncement)
    }

    @Test fun caseReceivesItsOwnBytesAndOnlyItsApplyResultChangesItsState() {
        val f = Fixture()
        f.info(0, "A3063", 47, protocol = words(0, 5))
        assertEquals(FirmwareUpdatePhase.UP_TO_DATE, f.phase(0))
        f.info(27, "A3122")
        val id = f.assetId(27)
        f.range(27, id, 34, 30)
        val response = f.writes.last()
        assertEquals(27, response.peer)
        assertArrayEquals(image.copyOfRange(34, 64), response.body.copyOfRange(12, 42))
        f.range(27, id, 34, 30)
        assertArrayEquals(response.body, f.writes.last().body)
        f.send(27, 9, words(id, 1))
        assertTrue(f.writes.none { it.type == 10 })
        f.range(27, id, 244, 20)
        f.send(27, 9, words(id, 1))
        assertEquals(FirmwareUpdatePhase.APPLYING, f.phase(27))
        f.send(27, 9, words(id, 1))
        assertEquals(1, f.writes.count { it.type == 10 })
        f.send(0, 0x0b, words(0, 1))
        assertEquals(FirmwareUpdatePhase.APPLYING, f.phase(27))
        f.send(27, 0x0b, words(0, 1))
        assertEquals(FirmwareUpdatePhase.ACCEPTED, f.phase(27))
        assertFalse(f.session.transferPending)
        f.session.close()
        assertEquals(FirmwareUpdatePhase.ACCEPTED, f.phase(27))
    }

    @Test fun readbackIdentifiesEachPartAndCannotServeOrApply() {
        val f = Fixture(readOnly = true)
        f.info(0, "A3064", 47)
        f.info(2, "A3063", 47)
        f.info(1, "A3122", 47)
        for (e in f.updates) {
            assertEquals("9B47", e.active)
            assertNull(e.staged)
            assertEquals(FirmwareUpdatePhase.DISCOVERED, e.phase)
            f.send(e.endpointId, 9, words(7, 1))
            f.range(e.endpointId, 7, 0, 44)
        }
        assertFalse(f.writes.any { it.type in setOf(5, 7, 10) })
    }

    @Test fun mismatchedModelStagedOrNewerVersionsNeverGetOfferedAnImage() {
        val f = Fixture()
        f.info(0, "A3064", build = 50)
        f.info(1, "A3122", staged = 46)
        f.info(2, "A2999")
        assertEquals(FirmwareUpdatePhase.DECLINED, f.phase(0))
        assertEquals(FirmwareUpdatePhase.DEFERRED, f.phase(1))
        assertFalse(f.writes.any { it.type == 5 })
    }

    @Test fun onlyExplicitRetryAppliesTheMatchingStagedBuildOnTheSameEndpoint() {
        val readback = Fixture(readOnly = true)
        readback.info(0, "A3063")
        readback.info(1, "A3122", staged = 47)
        assertEquals("9B47", readback.updates.last().staged)
        assertFalse(readback.writes.any { it.type == 10 })
        val retry = Fixture()
        retry.info(0, "A3063", 47)
        retry.info(1, "A3122", staged = 47)
        assertEquals(listOf(1), retry.writes.filter { it.type == 10 }.map { it.peer })
        assertFalse(retry.writes.any { it.type == 5 })
        retry.send(1, 0x0b, words(0, 6))
        assertEquals(FirmwareUpdatePhase.DEFERRED, retry.phase(1))
    }

    @Test fun malformedRangesAndPrematureCompletionNeverTriggerApply() {
        val f = Fixture()
        f.info(0, "A3064")
        val id = f.assetId(0)
        f.range(0, id, -1, 8)
        assertEquals(4, ByteBuffer.wrap(f.writes.last().body).short.toInt())
        f.range(0, id + 1, 0, 44)
        assertEquals(0x11, ByteBuffer.wrap(f.writes.last().body).short.toInt())
        f.send(0, 9, words(id, 1))
        assertFalse(f.writes.any { it.type == 10 })
        f.range(0, id, 500, 35)
        assertArrayEquals(image.copyOfRange(500, 512), f.writes.last().body.copyOfRange(12, 24))
        f.send(0, 9, words(id, 1))
        assertFalse(f.writes.any { it.type == 10 })
        f.send(0, 9, words(id, 0x0202))
        assertEquals(FirmwareUpdatePhase.DECLINED, f.phase(0))
        val before = f.writes.size
        f.range(0, id, 0, 33)
        assertEquals(before, f.writes.size)
    }

    private fun challengeOffer(id: Int, size: Int) =
        ByteBuffer.allocate(30).putInt(0x494d344d).putShort(2).putShort(id.toShort())
            .putLong(0).putLong(0).putInt(size).putShort(1).array()

    @Test fun appliesOnceWhenFirmwareFinishesBeforeTheSigningTicket() = checkSignedReply(firmwareFirst = true)

    @Test fun appliesOnceWhenTheSigningTicketFinishesBeforeFirmware() = checkSignedReply(firmwareFirst = false)

    private fun checkSignedReply(firmwareFirst: Boolean) {
        val challenge = ByteArray(404) { it.toByte() }
        val ticket = ByteArray(250) { (it + 1).toByte() }
        var challengeFirmware = -1
        val f = Fixture(caseOnly = true) { received, fw, done ->
            assertArrayEquals(challenge, received)
            challengeFirmware = fw
            done(challenge + ticket)
        }
        f.info(0, "A3064", 34, protocol = words(0, 5), activeMajor = 8)
        f.info(1, "A3122", 41, protocol = words(0, 5), activeMajor = 8)
        val fw = f.assetId(1)
        f.range(1, fw, 244, 20)
        f.send(1, 5, challengeOffer(2, challenge.size))
        fun answerRequest() {
            val req = f.writes.last { it.peer == 1 && it.type == 6 }.body
            val offset = ByteBuffer.wrap(req).getInt(2)
            val len = ByteBuffer.wrap(req).getShort(6).toInt()
            f.send(1, 7, words(0) + req + words(len) + challenge.copyOfRange(offset, offset + len))
        }
        answerRequest()
        answerRequest()
        answerRequest()
        assertEquals(fw, challengeFirmware)
        val id = f.assetId(1)
        assertNotEquals(fw, id)
        if (firmwareFirst) repeat(2) { f.send(1, 9, words(fw, 1)) }
        assertFalse(f.writes.any { it.type == 10 })
        f.send(1, 9, words(id, 1))
        f.range(1, id, 0, 23)
        f.send(1, 9, words(id, 1))
        assertTrue(f.writes.none { it.type == 10 })
        f.range(1, id, challenge.size + 5, 23)
        assertArrayEquals(ticket.copyOfRange(5, 28), f.writes.last().body.copyOfRange(12, 35))
        f.send(1, 9, words(id, 1))
        if (!firmwareFirst) {
            assertFalse(f.writes.any { it.type == 10 })
            f.send(1, 9, words(fw, 1))
        }
        assertEquals(1, f.writes.count { it.type == 10 })
        f.send(1, 9, words(id, 1))
        f.send(1, 9, words(fw, 1))
        assertEquals(1, f.writes.count { it.type == 10 })
        f.send(1, 0x0b, words(0, 1))
        assertTrue(f.session.allEndpointsFinished)
        assertEquals(FirmwareUpdatePhase.ACCEPTED, f.phase(1))
        assertTrue(f.writes.none { it.peer == 0 && it.type in setOf(5, 7, 0x0a) })
    }

    @Test fun ticketAndPackageHeadersDoNotCountAsFirmwareImageBytes() {
        val f = Fixture { _, _, done -> done(ByteArray(64)) }
        f.info(0, "A3063", 47)
        f.info(1, "A3122")
        val fw = f.assetId(1)
        f.send(1, 5, challengeOffer(2, 44))
        val req = f.writes.last { it.type == 6 }.body
        f.send(1, 7, words(0) + req + words(44) + ByteArray(44))
        val ticket = f.assetId(1)
        f.range(1, ticket, 0, 10)
        f.range(1, fw, 999, 44)
        assertFalse(f.updates.any { it.firmwareDataSent })
        f.range(1, fw, 0, 44)
        assertTrue(f.updates.last().firmwareRangeSent)
        assertFalse(f.updates.last().firmwareDataSent)
        f.range(1, fw, 243, 2) // One byte in the case image at 244.
        assertTrue(f.updates.last().firmwareDataSent)
        assertEquals(FirmwareUpdatePhase.PERSONALIZING, f.updates.last().phase)
    }

    @Test fun staleTicketCallbackCannotOfferToReusedDownstreamId() {
        var complete: ((ByteArray?) -> Unit)? = null
        val f = Fixture { _, _, done -> complete = done }
        f.info(0, "A3063", 47)
        f.info(1, "A3122")
        f.send(1, 5, challengeOffer(2, 44))
        val req = f.writes.last { it.type == 6 }.body
        f.send(1, 7, words(0) + req + words(44) + ByteArray(44))
        assertNotNull(complete)
        f.send(0, 0x19, words(1))
        f.info(1, "A3122", 47)
        val before = f.writes.size
        complete!!(ByteArray(64))
        assertEquals(before, f.writes.size)
        assertEquals(FirmwareUpdatePhase.UP_TO_DATE, f.phase(1))
    }

    @Test fun unrecognizedSecondCaseTicketIsDeclinedWithoutApplyingFirmware() {
        var signatures = 0
        val f = Fixture { _, _, done -> signatures++; done(ByteArray(64)) }
        f.info(0, "A3063", 47)
        f.info(1, "A3122")
        val fw = f.assetId(1)
        f.send(1, 5, challengeOffer(2, 44))
        val req = f.writes.last { it.type == 6 }.body
        f.send(1, 7, words(0) + req + words(44) + ByteArray(44))
        f.range(1, f.assetId(1), 44, 20)
        f.send(1, 9, words(f.assetId(1), 1))
        f.send(1, 5, challengeOffer(3, 44))
        assertEquals(1, signatures)
        assertEquals(FirmwareUpdatePhase.FAILED, f.phase(1))
        assertArrayEquals(words(fw), f.writes.last { it.type == 0x0c }.body)
        assertFalse(f.writes.any { it.type == 10 })
    }

    @Test fun releaseWaitsForEveryComponentAndIgnoresUnrelatedTraffic() {
        val f = Fixture()
        f.info(0, "A3064", 47)
        val afterRoot = f.session.lastActivitySerial
        f.send(0, 0x001c, words(0, 17))
        assertEquals(afterRoot, f.session.lastActivitySerial)
        f.info(12, "A3063", 47)
        f.send(0, 0x19, words(12))
        assertFalse(f.session.allEndpointsFinished)
        f.info(12, "A3122", 47)
        assertTrue(f.session.allEndpointsFinished)
        assertTrue(f.session.lastActivitySerial > afterRoot)
    }

    @Test fun waitsForAnInterruptedCaseAfterBothBudsHaveFinished() {
        val f = Fixture()
        f.info(0, "A3063", 47)
        f.info(2, "A3064", 47)
        f.info(1, "A3122")
        val old = f.assetId(1)
        f.range(1, old, 0, 44)
        f.send(0, 0x19, words(1))
        assertEquals(FirmwareUpdatePhase.INTERRUPTED, f.phase(1))
        assertFalse(f.session.allEndpointsFinished)

        f.info(7, "A3122")
        val resumed = f.assetId(7)
        assertNotEquals(old, resumed)
        f.range(7, resumed, 44, 44)
        assertArrayEquals(image.copyOfRange(44, 88), f.writes.last().body.copyOfRange(12, 56))
        f.range(7, resumed, 244, 20)
        f.send(7, 9, words(resumed, 1))
        f.send(7, 0x0b, words(0, 6))
        assertEquals(FirmwareUpdatePhase.DEFERRED, f.phase(7))
        assertTrue(f.session.allEndpointsFinished)
    }
}
