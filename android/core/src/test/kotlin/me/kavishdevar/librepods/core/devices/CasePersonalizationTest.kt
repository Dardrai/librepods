/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.math.BigInteger
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.SSLHandshakeException

class CasePersonalizationTest {
    private val parts = mapOf("rkos" to "RTKitOS", "sbd1" to "SoftwareBinaryDsp1", "icnf" to "RTKitIOConfig")
    private val nonce = "01234567".encodeToByteArray()
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-384").digest(bytes)
    private val nonceHash = hash(nonce).copyOf(32)
    private val stockDigests = parts.keys.associateWith { hash(it.encodeToByteArray()) }
    private fun int(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
    private fun short(value: Int) = byteArrayOf((value ushr 8).toByte(), value.toByte())
    private fun field(key: Int, bytes: ByteArray) = int(0x88b29100.toInt() + key) + int(bytes.size) + bytes
    private fun measurements(wire: Boolean, digests: Map<String, ByteArray>) = parts.entries.fold(byteArrayOf()) { data, (tag, name) ->
        val flags = short(if (wire) 256 else 1)
        data + field(16, field(17, tag.toByteArray()) + field(18, name.toByteArray()) + field(20, short(2)) +
            field(19, digests.getValue(tag)) + field(21,flags) + field(22,flags) + field(23,short(1)))
    }
    private fun stock(roseIndex: Int = 0, digests: Map<String, ByteArray> = stockDigests): ByteArray {
        val meta = field(0,int(1)) + field(3,"Rap".toByteArray()) + measurements(false, digests)
        val row = 44 + 40 * roseIndex
        val metaOffset = row + 40
        val header = ByteBuffer.allocate(metaOffset).apply {
            putInt(40, metaOffset - 44)
            putInt(row, 40)
            putInt(row + 4, 0x524f5345)
            putInt(row + 24, metaOffset)
            putInt(row + 28, meta.size)
        }
        return header.array() + meta
    }
    private fun challenge(roseIndex: Int = 0, caseNonce: ByteArray = nonce,
                          digests: Map<String, ByteArray> = stockDigests): ByteArray {
        val meta = field(1,"ROSE".toByteArray()) + field(3,"Rap".toByteArray()) + field(4,int(22)) + field(5,int(8228)) +
            field(6,ByteBuffer.allocate(8).putLong(12345678).array()) + field(7,caseNonce) + field(8,hash(caseNonce).copyOf(32)) +
            field(9,int(1)) + field(10,int(1)) + field(11,int(1)) + field(12,int(0)) + field(15,int(16)) +
            field(24,byteArrayOf(0)) + measurements(true, digests) + field(14,int(roseIndex))
        val header = ByteBuffer.allocate(84).apply {
            for (v in listOf(2,44,94+meta.size,0,0,0,0,84,10,44,40,40,0x494d344d,0,0,0,0,94,meta.size,0,0)) putInt(v)
        }
        return header.array() + field(2,short(10)) + meta
    }
    // Synthetic response from the injected test transport. No captured device identifiers or tickets.
    private fun der(tag: Int, body: ByteArray): ByteArray {
        val length = when { body.size < 128 -> byteArrayOf(body.size.toByte()); body.size < 256 -> byteArrayOf(0x81.toByte(),body.size.toByte()); else -> byteArrayOf(0x82.toByte()) + short(body.size) }
        return byteArrayOf(tag.toByte()) + (if (tag == 255) byteArrayOf(0) else byteArrayOf()) + length + body
    }
    private fun signedField(key: String, tag: Int, body: ByteArray) = der(255,der(48,der(22,key.toByteArray()) + der(tag,body)))
    private fun ticket(ecid: Long = 12345678, boundNonceHash: ByteArray = nonceHash,
        modifiedDigests: Set<String> = emptySet(), digests: Map<String, ByteArray> = stockDigests): ByteArray {
        var props = signedField("BNCH",4,boundNonceHash)
        for ((key,n) in mapOf("ECID" to ecid,"SDOM" to 1L,"BORD" to 22L,"CHIP" to 8228L)) {
            props += signedField(key,2,BigInteger.valueOf(n).toByteArray())
        }
        val manifest = parts.keys.fold(signedField("MANP",49,props)) { data, tag ->
            val measurement = digests.getValue(tag).copyOf()
            if (tag in modifiedDigests) measurement[0] = (measurement[0].toInt() xor 1).toByte()
            data + signedField(tag,49,signedField("DGST",4,measurement))
        }
        return der(48,der(22,"IM4M".toByteArray()) + der(2,byteArrayOf(0)) + der(49,signedField("MANB",49,manifest)) +
            der(4,byteArrayOf(1)) + der(48,byteArrayOf(1)))
    }
    private fun success(ticket: ByteArray) = ("STATUS=0&MESSAGE=SUCCESS&REQUEST_STRING=<plist><dict><key>Rap,Ticket</key><data>" +
        Base64.getEncoder().encodeToString(ticket) + "</data></dict></plist>").toByteArray()

    @Test fun caseBuildsTheStockRoseRequestAndBindsTheReplyToTheSameChallenge() = runBlocking {
        val c = challenge()
        val expectedTicket = ticket()
        val result = CasePersonalization.answer(c,10,stock()) { request ->
            val keys = applePlistFields(request)
            assertEquals("22", keys.plistValue("Rap,BoardID","integer"))
            assertEquals("8228", keys.plistValue("Rap,ChipID","integer"))
            assertEquals("12345678", keys.plistValue("Rap,ECID","integer"))
            val requestedNonce = Base64.getDecoder().decode(keys.plistValue("Rap,Nonce","data"))
            assertArrayEquals(nonceHash, requestedNonce)
            assertEquals("true", keys["@Rap,Ticket"]?.tagName)
            assertTrue(parts.values.all { keys["Rap,$it"]?.tagName == "dict" })
            success(ticket(boundNonceHash = requestedNonce))
        }
        val expected = (c + expectedTicket).also {
            ByteBuffer.wrap(it).putInt(8, it.size).putInt(76, c.size).putInt(80, expectedTicket.size)
        }
        assertArrayEquals(expected,result)
        assertNull(CasePersonalization.answer(c,10,stock()) { success(ticket(12345679)) })
        assertNull(CasePersonalization.answer(c,10,stock()) { "STATUS=94&MESSAGE=DENIED".toByteArray() })
    }

    @Test fun updatedPackageUsesItsOwnRoseRowMeasurementsAndCaseNonce() = runBlocking {
        val digests = parts.keys.associateWith { hash("future package $it".encodeToByteArray()) }
        val freshNonce = "98765432".encodeToByteArray()
        val freshNonceHash = hash(freshNonce).copyOf(32)
        val image = stock(roseIndex = 2, digests = digests)
        val requestChallenge = challenge(roseIndex = 2, caseNonce = freshNonce, digests = digests)
        val signedTicket = ticket(boundNonceHash = freshNonceHash, digests = digests)
        val result = CasePersonalization.answer(requestChallenge, 10, image) { request ->
            val keys = applePlistFields(request)
            assertArrayEquals(freshNonceHash, Base64.getDecoder().decode(keys.plistValue("Rap,Nonce", "data")))
            for ((tag, name) in parts) {
                val part = requireNotNull(keys["Rap,$name"])
                val digest = part.getElementsByTagName("data").item(0).textContent
                assertArrayEquals(digests.getValue(tag), Base64.getDecoder().decode(digest))
            }
            success(signedTicket)
        }
        val response = requireNotNull(result)
        assertArrayEquals(signedTicket, response.copyOfRange(requestChallenge.size, response.size))
        assertNull(CasePersonalization.answer(requestChallenge, 10, stock(roseIndex = 2)) {
            error("Old image measurements reached signing")
        })
        assertNull(CasePersonalization.answer(requestChallenge, 10, image) {
            success(ticket(boundNonceHash = freshNonceHash))
        })
        assertNull(CasePersonalization.answer(requestChallenge, 10, image) {
            success(ticket(digests = digests))
        })
    }

    @Test fun refusesUnrelatedPackageStaleAssetIdAndMalformedChallengeBeforeNetworking() = runBlocking {
        val c = challenge(); val image = stock()
        val changed = image.clone().apply { val at = indexOfSlice(hash("rkos".toByteArray())); this[at] = (this[at] + 1).toByte() }
        assertNull(CasePersonalization.answer(c,11,image) { error("wrong asset reached TSS") })
        assertNull(CasePersonalization.answer(c,10,changed) { error("wrong digest reached TSS") })
        assertNull(CasePersonalization.answer(c.copyOf(100),10,image) { error("truncated challenge reached TSS") })
        val wrongNonce = c.clone().apply { this[indexOfSlice(nonce)] = 9 }
        assertNull(CasePersonalization.answer(wrongNonce,10,image) { error("unbound nonce reached TSS") })
    }

    @Test fun captureReportsAppleHttpStatusOrRejectionSeparatelyFromAnUnmatchedTicket() = runBlocking {
        val failures = mutableListOf<FirmwareFailure>()
        suspend fun result(exchange: (ByteArray) -> ByteArray?) =
            CasePersonalization.answerWithDiagnostics(challenge(), 10, stock(), failures::add, exchange,
                onRetry = { fail("Permanent failures must not retry") })
        assertNull(result { checkFirmwareHttp(FirmwareStage.SIGNING, 403); null })
        assertNull(result { "STATUS=94&MESSAGE=private information".toByteArray() })
        assertNull(result { success(ticket(ecid = 12345679L)) })
        assertNull(result { throw IOException("network name", SSLHandshakeException("private certificate data")) })
        assertEquals(listOf(
            FirmwareFailure(FirmwareStage.SIGNING, FirmwareFailureReason.HTTP, 403),
            FirmwareFailure(FirmwareStage.SIGNING, FirmwareFailureReason.REJECTED, 94),
            FirmwareFailure(FirmwareStage.TICKET, FirmwareFailureReason.MISMATCH,
                mismatchedTicketChecks = listOf(FirmwareTicketCheck.ECID)),
            FirmwareFailure(FirmwareStage.SIGNING, FirmwareFailureReason.TLS),
        ), failures)
        assertTrue(failures.none { it.description.contains("private") })
    }

    @Test fun ticketDiagnosticsReportEveryMismatchWithoutLoggingValues() = runBlocking {
        val failures = mutableListOf<FirmwareFailure>()
        val wrongNonceHash = hash("different synthetic nonce".toByteArray()).copyOf(32)
        val result = CasePersonalization.answerWithDiagnostics(challenge(), 10, stock(), failures::add, exchange = {
            success(ticket(ecid = 12345679, boundNonceHash = wrongNonceHash, modifiedDigests = setOf("rkos", "icnf")))
        })
        assertNull(result)
        assertEquals(
            listOf(FirmwareTicketCheck.ECID, FirmwareTicketCheck.BNCH, FirmwareTicketCheck.RKOS, FirmwareTicketCheck.ICNF),
            failures.single().mismatchedTicketChecks,
        )
        assertEquals(
            "Case ticket: ticket does not match this case and firmware (case identity, nonce hash, RTKit digest, I/O digest)",
            failures.single().description,
        )
    }

    @Test fun signingRetriesTheSameValidatedChallengeAndOnlyReportsTerminalFailures() = runBlocking {
        val retries = mutableListOf<FirmwareSigningRetry>()
        val requests = mutableListOf<ByteArray>()
        val result = CasePersonalization.answerWithDiagnostics(challenge(), 10, stock(), { fail(it.description) },
            exchange = { xml ->
                requests.add(xml)
                when (requests.size) {
                    1 -> throw IOException("private DNS detail", UnknownHostException("private hostname"))
                    2 -> checkFirmwareHttp(FirmwareStage.SIGNING, 503)
                }
                success(ticket())
            }, onRetry = retries::add)
        assertNotNull(result)
        assertEquals(3, requests.size)
        assertTrue(requests.all { it.contentEquals(requests.first()) })
        assertEquals(listOf(
            FirmwareSigningRetry(2, 3, FirmwareFailure(FirmwareStage.SIGNING, FirmwareFailureReason.DNS)),
            FirmwareSigningRetry(3, 3, FirmwareFailure(FirmwareStage.SIGNING, FirmwareFailureReason.HTTP, 503)),
        ), retries)
    }

    @Test fun retiringTheChallengeBeforeOrDuringTheExchangePreventsAnotherAttemptAndTicketDelivery() = runBlocking {
        var current = false
        var calls = 0
        suspend fun check(exchange: () -> ByteArray) {
            try {
                CasePersonalization.answerWithDiagnostics(challenge(), 10, stock(), { fail(it.description) },
                    exchange = { calls++; exchange() }, isCurrent = { current }, onRetry = { current = false })
                fail("Stale challenge completed")
            } catch (expected: CancellationException) {
                assertFalse(current)
            }
        }
        check { error("Stale challenge reached Apple") }
        assertEquals(0, calls)
        current = true
        check { throw SocketTimeoutException() }
        assertEquals(1, calls)
        current = true
        check { current = false; success(ticket()) }
        assertEquals(2, calls)
    }
    private fun ByteArray.indexOfSlice(slice: ByteArray) = (0..size-slice.size).first { offset -> slice.indices.all { this[offset+it] == slice[it] } }
}
