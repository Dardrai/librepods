/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal object CaseSigningService {
    private const val ENDPOINT = "https://gs.apple.com/TSS/controller?action=2"
    private const val REQUEST_TIMEOUT_MS = 30_000L
    private const val MAX_ATTEMPTS = 3
    const val MAX_REPLY = 64 * 1024

    suspend fun check(onRetry: (FirmwareSigningRetry) -> Unit, open: (URL) -> HttpsURLConnection = ::openHttps): FirmwareFailure? {
        return try {
            withRetry(FirmwareStage.SIGNING_CHECK, { true }, onRetry) {
                request("HEAD", open) { connection ->
                    // TSS can require authentication or reject HEAD. Both establish reachability without a signing request.
                    val status = connection.responseCode
                    if (status !in 200..299 && status != 401 && status != 405) checkFirmwareHttp(FirmwareStage.SIGNING_CHECK, status)
                }
            }
            null
        } catch (error: FirmwareRequestException) {
            error.failure
        }
    }

    suspend fun ticket(xml: ByteArray): ByteArray = request("POST", ::openHttps) { connection ->
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "text/xml; charset=utf-8")
        connection.setFixedLengthStreamingMode(xml.size)
        connection.outputStream.use { it.write(xml) }
        checkFirmwareHttp(FirmwareStage.SIGNING, connection.responseCode)
        connection.inputStream.use { it.readNBytes(MAX_REPLY + 1) }
    }

    private fun openHttps(url: URL) = url.openConnection() as HttpsURLConnection

    private suspend fun <T> request(method: String, open: (URL) -> HttpsURLConnection, operation: (HttpsURLConnection) -> T): T =
        open(URL(ENDPOINT)).withFirmwareHttpDeadline(REQUEST_TIMEOUT_MS) {
            instanceFollowRedirects = false
            useCaches = false
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 20_000
            setRequestProperty("Accept-Encoding", "identity")
            operation(this)
        }

    suspend fun ensureCurrent(isCurrent: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw CancellationException("Case signing challenge retired")
    }

    suspend fun <T> withRetry(stage: FirmwareStage, isCurrent: () -> Boolean, onRetry: (FirmwareSigningRetry) -> Unit,
                              exchange: suspend () -> T): T {
        var attempt = 1
        while (true) {
            ensureCurrent(isCurrent)
            val failure = try {
                val result = exchange()
                ensureCurrent(isCurrent)
                return result
            } catch (error: IOException) {
                error.firmwareFailureAt(stage)
            }
            ensureCurrent(isCurrent)
            if (attempt == MAX_ATTEMPTS || !failure.isRetryable()) throw FirmwareRequestException(failure)
            onRetry(FirmwareSigningRetry(attempt + 1, MAX_ATTEMPTS, failure))
            delay(1_000L * attempt)
            attempt++
        }
    }

    private fun FirmwareFailure.isRetryable(): Boolean = when (reason) {
        FirmwareFailureReason.DNS, FirmwareFailureReason.CONNECTION, FirmwareFailureReason.CONNECTION_LOST,
        FirmwareFailureReason.TIMEOUT, FirmwareFailureReason.IO -> true
        FirmwareFailureReason.HTTP -> status in setOf(408, 429, 500, 502, 503, 504)
        else -> false
    }
}
