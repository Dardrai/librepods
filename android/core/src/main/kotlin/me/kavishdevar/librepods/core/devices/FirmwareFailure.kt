/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import org.xml.sax.SAXException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.CharacterCodingException
import java.security.cert.CertificateException
import java.security.cert.CertPathValidatorException
import java.util.zip.ZipException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

enum class FirmwareStage(val label: String) {
    CATALOG("Apple catalog"), DOWNLOAD("Firmware download"), VERIFY("Package verification"),
    CHALLENGE("Case signing request"), SIGNING_CHECK("Apple signing reachability"), SIGNING("Apple case signing"), TICKET("Case ticket"),
}

enum class FirmwareFailureReason(val label: String) {
    TIMEOUT("timed out"), IO("I/O failed"), HTTP("HTTP status"), REJECTED("Apple rejected the request, status"),
    DNS("host name could not be resolved"), CONNECTION("connection could not be established"),
    CONNECTION_LOST("connection closed before the response completed"), TLS("secure connection could not be verified or established"),
    INVALID("unexpected format or content"), SIZE("incorrect length"), CHECKSUM("SHA-256 mismatch"),
    MISMATCH("ticket does not match this case and firmware"),
}

enum class FirmwareTicketCheck(val label: String) {
    MANIFEST("manifest"), ECID("case identity"), BNCH("nonce hash"), CHIP("chip"), BORD("board"),
    SDOM("security domain"), ICNF("I/O digest"), RKOS("RTKit digest"), SBD1("DSP digest"),
}

/** Only fixed labels and numeric status codes may cross into the tester's exported log. */
data class FirmwareFailure(
    val stage: FirmwareStage, val reason: FirmwareFailureReason, val status: Int? = null,
    val mismatchedTicketChecks: List<FirmwareTicketCheck> = emptyList(),
) {
    val description get() = buildString {
        append("${stage.label}: ${reason.label}")
        status?.let { append(" $it") }
        if (mismatchedTicketChecks.isNotEmpty())
            append(mismatchedTicketChecks.joinToString(prefix = " (", postfix = ")") { it.label })
    }
}

data class FirmwareSigningRetry(val nextAttempt: Int, val maxAttempts: Int, val failure: FirmwareFailure)

internal class FirmwareRequestException(val failure: FirmwareFailure) : IOException()

internal fun firmwareFailure(stage: FirmwareStage, reason: FirmwareFailureReason, status: Int? = null,
    mismatchedTicketChecks: List<FirmwareTicketCheck> = emptyList()): Nothing =
    throw FirmwareRequestException(FirmwareFailure(stage, reason, status, mismatchedTicketChecks))

internal fun checkFirmwareHttp(stage: FirmwareStage, status: Int) {
    if (status != 200) firmwareFailure(stage, FirmwareFailureReason.HTTP, status.takeIf { it in 100..599 })
}

internal fun IOException.firmwareFailureAt(stage: FirmwareStage): FirmwareFailure {
    if (this is FirmwareRequestException) return failure
    val signing = stage == FirmwareStage.SIGNING || stage == FirmwareStage.SIGNING_CHECK
    val reason = if (signing) signingNetworkReason() else null
    return FirmwareFailure(stage, reason ?: when (this) {
        is SocketTimeoutException -> FirmwareFailureReason.TIMEOUT
        is EOFException -> FirmwareFailureReason.SIZE
        is CharacterCodingException, is ZipException -> FirmwareFailureReason.INVALID
        else -> FirmwareFailureReason.IO
    })
}

private fun IOException.signingNetworkReason(): FirmwareFailureReason? {
    // Platform HTTPS often wraps the underlying network or trust error in another IOException.
    val causes = generateSequence<Throwable>(this) { it.cause }.take(12).toList()
    return when {
        causes.any { it is SSLPeerUnverifiedException || it is CertificateException || it is CertPathValidatorException } ->
            FirmwareFailureReason.TLS
        causes.any { it is UnknownHostException } -> FirmwareFailureReason.DNS
        causes.any { it is SocketTimeoutException } -> FirmwareFailureReason.TIMEOUT
        causes.any { it is ConnectException || it is NoRouteToHostException } -> FirmwareFailureReason.CONNECTION
        causes.any { it is SocketException || it is EOFException } -> FirmwareFailureReason.CONNECTION_LOST
        causes.any { it is SSLException } -> FirmwareFailureReason.TLS
        else -> null
    }
}

internal inline fun <T> firmwareStep(stage: FirmwareStage, onFailure: (FirmwareFailure) -> Unit, work: () -> T): T? {
    val failure = try {
        return work()
    } catch (e: IOException) {
        e.firmwareFailureAt(stage)
    } catch (expected: IllegalArgumentException) {
        FirmwareFailure(stage, FirmwareFailureReason.INVALID)
    } catch (expected: SAXException) {
        FirmwareFailure(stage, FirmwareFailureReason.INVALID)
    }
    onFailure(failure)
    return null
}
