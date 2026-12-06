/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

class CaseSigningServiceTest {
    private open class Response(url: URL, private val status: Int) : HttpsURLConnection(url) {
        @Volatile
        var closed = false
        override fun getResponseCode(): Int = status
        override fun disconnect() { closed = true }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite(): String = error("Unused")
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private class SlowResponse : Response(URL("https://gs.apple.com"), 200) {
        private val disconnected = CountDownLatch(1)
        val reading = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        override fun disconnect() {
            super.disconnect()
            disconnected.countDown()
        }
        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                reads.incrementAndGet()
                reading.complete(Unit)
                if (disconnected.await(5, TimeUnit.MILLISECONDS)) throw IOException("Disconnected")
                return 1
            }
        }
    }

    @Test fun reachabilityOnlyUsesHeadAtTheExactTicketUrlAndNeverFollowsRedirects() = runBlocking {
        for (status in listOf(200, 204, 401, 405, 302, 403, 404)) {
            lateinit var connection: Response
            val result = CaseSigningService.check({ fail("Unexpected retry") }) { url ->
                assertEquals("https://gs.apple.com/TSS/controller?action=2", url.toExternalForm())
                Response(url, status).also { connection = it }
            }
            assertEquals("HEAD", connection.requestMethod)
            assertFalse(connection.doOutput)
            assertFalse(connection.instanceFollowRedirects)
            assertFalse(connection.useCaches)
            assertTrue(connection.closed)
            assertEquals(setOf("Accept-Encoding"), connection.requestProperties.keys)
            assertSame(HttpsURLConnection.getDefaultHostnameVerifier(), connection.hostnameVerifier)
            assertSame(HttpsURLConnection.getDefaultSSLSocketFactory(), connection.sslSocketFactory)
            if (status in listOf(302, 403, 404)) {
                assertEquals(FirmwareFailure(FirmwareStage.SIGNING_CHECK, FirmwareFailureReason.HTTP, status), result)
            } else assertNull(result)
        }
    }

    @Test fun stopsAfterThreeTransientErrorsAndReturnsOnlyAFixedReason() = runBlocking {
        val retries = mutableListOf<FirmwareSigningRetry>()
        var attempts = 0
        val terminal = CaseSigningService.check(retries::add) {
            attempts++
            throw NoRouteToHostException("private IP address here")
        }
        val expected = FirmwareFailure(FirmwareStage.SIGNING_CHECK, FirmwareFailureReason.CONNECTION)
        assertEquals(3, attempts)
        assertEquals(listOf(FirmwareSigningRetry(2, 3, expected), FirmwareSigningRetry(3, 3, expected)), retries)
        assertEquals(expected, terminal)
        assertFalse(requireNotNull(terminal).description.contains("private"))
    }

    @Test fun cancellingDuringBackoffStopsAllFurtherConnections() = runBlocking {
        val backingOff = CompletableDeferred<Unit>()
        var attempts = 0
        val check = launch {
            CaseSigningService.check({ backingOff.complete(Unit) }) {
                attempts++
                throw ConnectException()
            }
            fail("Reachability returned after cancellation")
        }
        backingOff.await()
        check.cancelAndJoin()
        assertTrue(check.isCancelled)
        assertEquals(1, attempts)
    }

    @Test fun distinguishesAResetFromAReadTimeout() {
        assertEquals(FirmwareFailureReason.CONNECTION_LOST, SocketException().firmwareFailureAt(FirmwareStage.SIGNING).reason)
        assertEquals(FirmwareFailureReason.TIMEOUT, SocketTimeoutException().firmwareFailureAt(FirmwareStage.SIGNING).reason)
    }

    @Test fun retriesTransportErrorsWrappedByTls() = runBlocking {
        val reasons = mutableListOf<FirmwareFailureReason>()
        var attempts = 0
        val transportFailures = listOf(EOFException(), SocketTimeoutException())
        val response = CaseSigningService.withRetry(FirmwareStage.SIGNING, { true }, { reasons.add(it.failure.reason) }) {
            val failure = transportFailures.getOrNull(attempts++)
            if (failure != null) throw SSLException("Read failed", failure)
            "Apple response"
        }
        assertEquals("Apple response", response)
        assertEquals(3, attempts)
        assertEquals(listOf(FirmwareFailureReason.CONNECTION_LOST, FirmwareFailureReason.TIMEOUT), reasons)
    }

    @Test fun certificateAndHostnameErrorsStayTerminalEvenWithATransportCause() {
        val socket = SocketException()
        val certificate = SSLException("Trust error", CertificateException(socket))
        val hostname = SSLPeerUnverifiedException("Wrong hostname").apply { initCause(socket) }
        for (error in listOf(certificate, hostname)) {
            assertEquals(FirmwareFailureReason.TLS, error.firmwareFailureAt(FirmwareStage.SIGNING).reason)
        }
    }

    @Test fun deadlineDisconnectsAnActivelyStreamingResponse() {
        val response = SlowResponse()
        assertThrows(SocketTimeoutException::class.java) {
            runBlocking {
                response.withFirmwareHttpDeadline(350) { inputStream.use { it.readNBytes(1024) } }
            }
        }
        assertTrue(response.closed)
        assertTrue(response.reads.get() in 1 until 1024)
    }

    @Test fun cancellingAnActiveResponseClosesItWithoutClassifyingATimeout() = runBlocking {
        val response = SlowResponse()
        val read = launch {
            try {
                response.withFirmwareHttpDeadline(20_000) { inputStream.use { it.readNBytes(1024) } }
                fail("Cancelled response completed")
            } catch (expected: CancellationException) {
                assertTrue(response.closed)
                throw expected
            }
        }
        response.reading.await()
        read.cancelAndJoin()
        assertTrue(read.isCancelled)
        assertTrue(response.closed)
    }
}
