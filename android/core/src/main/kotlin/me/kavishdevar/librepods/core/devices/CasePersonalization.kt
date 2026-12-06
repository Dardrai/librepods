/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/** The A3122 ROSE ticket exchange. The case supplies a new nonce and verifies Apple's signature. */
internal object CasePersonalization {
    private const val IM4M = 0x494D344D
    private const val ROSE = 0x524F5345
    private val subfiles = mapOf("icnf" to "RTKitIOConfig", "rkos" to "RTKitOS", "sbd1" to "SoftwareBinaryDsp1")

    private const val BOARD = 22L
    private const val CHIP = 0x2024L
    private const val DOMAIN = 1L
    private data class Request(val ecid: BigInteger, val nonceHash: ByteArray, val parts: Map<String, ByteArray>)

    suspend fun answer(challenge: ByteArray, firmwareId: Int, firmware: ByteArray,
                       exchange: suspend (ByteArray) -> ByteArray? = CaseSigningService::ticket): ByteArray? =
        answerWithDiagnostics(challenge, firmwareId, firmware, {}, exchange)

    suspend fun answerWithDiagnostics(challenge: ByteArray, firmwareId: Int, firmware: ByteArray, onFailure: (FirmwareFailure) -> Unit,
        exchange: suspend (ByteArray) -> ByteArray? = CaseSigningService::ticket, isCurrent: () -> Boolean = { true },
        onRetry: (FirmwareSigningRetry) -> Unit = {}): ByteArray? {
        CaseSigningService.ensureCurrent(isCurrent)
        val request = firmwareStep(FirmwareStage.CHALLENGE, onFailure) { parseChallenge(challenge, firmwareId, firmware) } ?: return null
        val xml = request.plist()
        val reply = firmwareStep(FirmwareStage.SIGNING, onFailure) {
            CaseSigningService.withRetry(FirmwareStage.SIGNING, isCurrent, onRetry) {
                exchange(xml) ?: firmwareFailure(FirmwareStage.SIGNING, FirmwareFailureReason.IO)
            }
        } ?: return null
        val response = firmwareStep(FirmwareStage.TICKET, onFailure) {
            require(reply.size <= CaseSigningService.MAX_REPLY)
            val status = "STATUS=0&MESSAGE=SUCCESS&REQUEST_STRING="
            val content = reply.decodeToString(throwOnInvalidSequence = true)
            val code = appleStatus.find(content)?.groupValues?.get(1)?.toIntOrNull()
            if (code != null && code != 0) firmwareFailure(FirmwareStage.SIGNING, FirmwareFailureReason.REJECTED, code)
            require(content.startsWith(status))
            val rsp = applePlistFields(content.substring(status.length).trimEnd('\u0000').encodeToByteArray())
            val ticket = Base64.getDecoder().decode(rsp.plistValue("Rap,Ticket", "data").filterNot(Char::isWhitespace))
            val mismatches = caseTicketMismatches(ticket, request)
            if (mismatches.isNotEmpty())
                firmwareFailure(FirmwareStage.TICKET, FirmwareFailureReason.MISMATCH, mismatchedTicketChecks = mismatches)
            (challenge + ticket).also { response ->
                ByteBuffer.wrap(response).putInt(8, response.size).putInt(76, challenge.size).putInt(80, ticket.size)
            }
        }
        CaseSigningService.ensureCurrent(isCurrent)
        return response
    }

    private val appleStatus = Regex("""^STATUS=(-?\d{1,5})(?:&|$)""")

    private fun parseChallenge(challenge: ByteArray, firmwareId: Int, firmware: ByteArray): Request {
        require(challenge.size in 95..8192 && firmwareId in 1..65535)
        val header = ByteBuffer.wrap(challenge)
        require((0..10).map { header.getInt(it * 4) } == listOf(2, 44, challenge.size, 0, 0, 0, 0, 84, 10, 44, 40))
        require((0..9).map { header.getInt(44 + it * 4) } == listOf(40, IM4M, 0, 0, 0, 0, 94, challenge.size - 94, 0, 0))
        require(tlvs(challenge, 84, 10).only(2, 2).number() == firmwareId.toLong())
        val fields = tlvs(challenge, 94, challenge.size - 94)
        require(fields.only(1, 4).decodeToString() == "ROSE" && fields.only(3, 3).decodeToString() == "Rap")
        require(fields.keys == setOf(1, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 15, 16, 24))
        require(fields.only(4, 4).number() == BOARD && fields.only(5, 4).number() == CHIP)
        val ecid = BigInteger(1, fields.only(6, 8))
        val nonce = fields.only(7, 8)
        val nonceHash = fields.only(8, 32)
        require(ecid.signum() > 0 && fields.only(9, 4).number() == DOMAIN)
        require(fields.only(10, 4).number() == 1L && fields.only(11, 4).number() == 1L && fields.only(24, 1).number() == 0L)
        require(MessageDigest.getInstance("SHA-384").digest(nonce).copyOf(32).contentEquals(nonceHash))
        val parts = measurements(fields, true)
        fields.only(12, 4)
        fields.only(15, 4)
        verifyPackage(fields.only(14, 4).number(), parts, firmware)
        return Request(ecid, nonceHash, parts)
    }

    private fun verifyPackage(index: Long, parts: Map<String, ByteArray>, firmware: ByteArray) {
        val image = ByteBuffer.wrap(firmware)
        require(firmware.size >= 84 && index < image.getInt(40) / 40L)
        val row = 44 + 40 * index.toInt()
        require(row >= 44 && row <= firmware.size - 40 && image.getInt(row + 4) == ROSE)
        val stock = tlvs(firmware, image.getInt(row + 24), image.getInt(row + 28))
        require(stock.only(0, 4).number() == 1L && stock.only(3, 3).decodeToString() == "Rap")
        val authorized = measurements(stock, false)
        require(parts.all { (key, digest) -> digest.contentEquals(authorized.getValue(key)) })
    }

    private fun Request.plist(): ByteArray = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict><key>@Rap,Ticket</key><true/>")
        for ((k, v) in mapOf("BoardID" to BOARD, "ChipID" to CHIP, "ECID" to ecid, "SecurityDomain" to DOMAIN)) {
            append("<key>Rap,$k</key><integer>$v</integer>")
        }
        append("<key>Rap,ProductionMode</key><true/><key>Rap,SecurityMode</key><true/>")
        // Tahoe's ROSE signer uses the verified hash from the case's challenge for Rap,Nonce.
        append("<key>Rap,Nonce</key><data>${Base64.getEncoder().encodeToString(nonceHash)}</data>")
        for ((tag, digest) in parts) {
            append("<key>Rap,${subfiles.getValue(tag)}</key><dict><key>Digest</key><data>${Base64.getEncoder().encodeToString(digest)}</data>")
            append("<key>ESEC</key><true/><key>EPRO</key><true/><key>Trusted</key><true/></dict>")
        }
        append("</dict></plist>")
    }.encodeToByteArray()

    private fun tlvs(bytes: ByteArray, offset: Int, length: Int): Map<Int, List<ByteArray>> {
        require(length >= 0 && offset in 0..bytes.size - length && length <= 8192)
        val data = ByteBuffer.wrap(bytes, offset, length)
        val fields = mutableMapOf<Int, MutableList<ByteArray>>()
        while (data.hasRemaining()) {
            require(data.remaining() >= 8)
            val key = data.int
            require(key ushr 8 == 0x88b291)
            val size = data.int
            require(size in 0..data.remaining())
            fields.getOrPut(key and 255) { mutableListOf() }.add(ByteArray(size).also(data::get))
        }
        return fields
    }

    private fun Map<Int, List<ByteArray>>.only(key: Int, size: Int) =
        requireNotNull(get(key)?.singleOrNull()).also { require(it.size == size) }

    private fun ByteArray.number(): Long = fold(0L) { v, b -> v * 256 + (b.toInt() and 255) }

    private fun measurements(fields: Map<Int, List<ByteArray>>, fromCase: Boolean): Map<String, ByteArray> {
        val rows = requireNotNull(fields[16])
        require(rows.size == subfiles.size)
        return buildMap {
            for (row in rows) {
                val f = tlvs(row, 0, row.size)
                val tag = f.only(17, 4).decodeToString()
                val name = requireNotNull(subfiles[tag])
                require(f.keys == (17..23).toSet() && f.only(18,name.length).decodeToString() == name)
                require(f.only(20, 2).number() == 2L && f.only(23, 2).number() == 1L)
                // The case expands ESEC and EPRO into a byte pair in host order. The stock file uses big endian.
                val secure = if (fromCase) 256L else 1L
                require(f.only(21, 2).number() == secure && f.only(22, 2).number() == secure)
                require(put(tag, f.only(19, 48)) == null)
            }
        }
    }

    private fun caseTicketMismatches(ticket: ByteArray, request: Request): List<FirmwareTicketCheck> {
        require(ticket.size in 100..32_768)
        val root = der(ticket).singleOrNull()?.takeIf { it.first == 0x30 } ?: return listOf(FirmwareTicketCheck.MANIFEST)
        val outer = der(root.second)
        require(outer.map { it.first } == listOf(0x16, 2, 0x31, 4, 0x30))
        require(outer[0].second.decodeToString() == "IM4M" && outer[3].second.isNotEmpty() && outer[4].second.isNotEmpty())
        val manifest = derFields(derFields(outer[2].second).value("MANB", 0x31))
        val props = derFields(manifest.value("MANP", 0x31))
        return buildList {
            if (BigInteger(props.value("ECID", 2)) != request.ecid) add(FirmwareTicketCheck.ECID)
            if (!props.value("BNCH", 4).contentEquals(request.nonceHash)) add(FirmwareTicketCheck.BNCH)
            if (BigInteger(props.value("CHIP", 2)) != BigInteger.valueOf(CHIP)) add(FirmwareTicketCheck.CHIP)
            if (BigInteger(props.value("BORD", 2)) != BigInteger.valueOf(BOARD)) add(FirmwareTicketCheck.BORD)
            if (BigInteger(props.value("SDOM", 2)) != BigInteger.valueOf(DOMAIN)) add(FirmwareTicketCheck.SDOM)
            for ((tag, digest) in request.parts) {
                if (!derFields(manifest.value(tag, 0x31)).value("DGST", 4).contentEquals(digest))
                    add(FirmwareTicketCheck.valueOf(tag.uppercase()))
            }
        }
    }

    private fun Map<String, Pair<Int, ByteArray>>.value(key: String, kind: Int) =
        requireNotNull(get(key)).also { require(it.first == kind) }.second

    private fun derFields(set: ByteArray): Map<String, Pair<Int, ByteArray>> = buildMap {
        for ((tag, wrapped) in der(set)) {
            require(tag == 0xff)
            val sequence = requireNotNull(der(wrapped).singleOrNull())
            require(sequence.first == 0x30)
            val pair = der(sequence.second)
            require(pair.size == 2 && pair[0].first == 0x16 && pair[0].second.size == 4)
            require(put(pair[0].second.decodeToString(), pair[1]) == null)
        }
    }

    private fun der(bytes: ByteArray): List<Pair<Int, ByteArray>> = buildList {
        var cursor = 0
        fun next(): Int {
            require(cursor < bytes.size)
            return bytes[cursor++].toInt() and 255
        }
        while (cursor < bytes.size) {
            val tag = next()
            if (tag and 31 == 31) while (next() and 128 != 0) { /* high-tag-number form */ }
            var size = next()
            if (size >= 128) {
                val width = size - 128
                require(width in 1..2)
                size = next()
                if (width == 2) size = 256 * size + next()
            }
            require(size <= bytes.size - cursor)
            add(tag to bytes.copyOfRange(cursor, cursor + size))
            cursor += size
        }
    }
}
