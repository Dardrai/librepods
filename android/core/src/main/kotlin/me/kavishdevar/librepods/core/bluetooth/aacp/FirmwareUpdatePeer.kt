/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.displayVersion
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateWire.u16
import me.kavishdevar.librepods.core.devices.FirmwareFamily

// MTIC and battery reports have only been decoded for the Pro 3.
internal val firmwareBudModels = FirmwareFamily.PRO_3.budModels

internal class FirmwareUpdatePeer(val id: Int) {
    private var sequence = 0
    var syncReceived = false
    var outstandingSyncs = 0
    var protocolVersion = 0
    var transferProtocol = false
    var paused = false
    var model: String? = null
    var active: List<Long>? = null
    var staged: List<Long>? = null
    var activeReported = false
    var readGeneration = 0
    var caseRouteCheckPending = false
    var progressSerial = 0L
    val hasVersions get() = active != null && staged != null
    var phase: FirmwareUpdatePhase? = null
    var firmwareId = 0
    var firmwareOfferAcknowledged = false
    var firmwareRangeSent = false
    var firmwareDataSent = false
    var firmwareProcessed = false
    var mtic: CaseMtic? = null
    var mticProgress = 0L
    var challenge: FirmwareSigningChallenge? = null
    var ticketId = 0
    var ticket: ByteArray? = null
    var ticketDataSent = false
        private set

    fun message(type: Int, body: ByteArray): ByteArray {
        sequence = sequence % 65535 + 1
        return FirmwareUpdateWire.words(type, body.size, sequence) + body
    }

    fun installationPhase(root: FirmwareUpdatePeer, offer: FirmwareOffer, active: List<Long>, staged: List<Long>): FirmwareUpdatePhase = when {
        root.model !in offer.family.budModels || model !in offer.family.components -> FirmwareUpdatePhase.DECLINED
        !transferProtocol || !root.transferProtocol || root.active?.displayVersion() == null -> FirmwareUpdatePhase.DECLINED
        active.displayVersion() == null -> FirmwareUpdatePhase.DECLINED
        active == offer.version -> FirmwareUpdatePhase.UP_TO_DATE
        offer.olderThan(active) -> FirmwareUpdatePhase.DECLINED
        model == offer.family.caseModel && !offer.hasCaseImages -> FirmwareUpdatePhase.DECLINED
        staged == offer.version -> FirmwareUpdatePhase.APPLYING
        staged.any { it != 0L } -> FirmwareUpdatePhase.DEFERRED
        else -> FirmwareUpdatePhase.OFFERED
    }

    fun recordTicketRange(offset: Long, count: Int) {
        // The personalized response begins with an echo of the case's own challenge.
        if (offset + count > requireNotNull(challenge).bytes.size) ticketDataSent = true
    }

    fun recordRange(offer: FirmwareOffer, offset: Long, count: Int): Boolean {
        if (firmwareDataSent) return false
        val imageBytes = offer.containsImageBytes(model, offset, count)
        if (firmwareRangeSent && !imageBytes) return false
        firmwareRangeSent = true
        firmwareDataSent = imageBytes
        return true
    }
}

internal class FirmwareSigningChallenge(val id: Int, size: Int) {
    val bytes = ByteArray(size)
    private var offset = 0
    private var awaitingReply = false
    private val requestLength get() = minOf(192, bytes.size - offset)
    val complete get() = offset == bytes.size

    fun nextRequest(): ByteArray? {
        if (awaitingReply || complete) return null
        awaitingReply = true
        return ByteBuffer.allocate(8).putShort(id.toShort()).putInt(offset).putShort(requestLength.toShort()).array()
    }

    enum class Reply { IGNORED, INVALID, RECEIVED }

    fun receive(data: ByteBuffer): Reply {
        if (!awaitingReply || data.remaining() < 12) return Reply.IGNORED
        val status = data.u16()
        val receivedId = data.u16()
        val receivedOffset = data.uint32()
        val requested = data.u16()
        val size = data.u16()
        if (receivedId != id || receivedOffset != offset.toLong() || requested != requestLength) return Reply.IGNORED
        awaitingReply = false
        if (status != 0 || data.remaining() != size || size !in 1..requested) return Reply.INVALID
        data.get(bytes, offset, size)
        offset += size
        return Reply.RECEIVED
    }
}

/** UARP fields shared by the session and its packet summaries. */
internal object FirmwareUpdateWire {
    val modelRequest = byteArrayOf(0xbc.toByte(), 9, 0x63, 0, 0x20, 0, 0, 0, 1)
    private val modelResponse = byteArrayOf(0xbc.toByte(), 9, 0x63, 0, 0x21, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 5)

    fun modelFromReply(data: ByteBuffer): String? {
        if (data.remaining() != modelResponse.size + 5) return null
        for (expected in modelResponse) if (data.get() != expected) return null
        val id = data.rest().decodeToString()
        return id.takeIf { it.length == 5 && it[0] == 'A' && it.drop(1).all { digit -> digit in '0'..'9' } }
    }

    fun List<Long>.displayVersion(): String? {
        val (major, branch, revision, suffix) = this
        if (major == 0L || branch !in 0L..25L || suffix != 0L) return null
        return "${major}${'A' + branch.toInt()}$revision"
    }

    fun header(data: ByteBuffer): Int? {
        val type = data.u16()
        val size = data.u16()
        data.short // Sender's sequence is independent of our outgoing sequence.
        return type.takeIf { data.remaining() == size }
    }
    fun ByteBuffer.u16() = short.toInt() and 0xffff
    fun ByteBuffer.rest() = ByteArray(remaining()).also { get(it) }
    fun intBytes(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()
    fun words(vararg values: Int): ByteArray = ByteBuffer.allocate(values.size * 2).apply {
        for (value in values) putShort(value.toShort())
    }.array()

    fun challengeHeader(body: ByteArray): Pair<Int, Int>? {
        val fields = ByteBuffer.wrap(body)
        if (fields.int != 0x494d344d || fields.u16() != 2) return null
        val id = fields.u16()
        if (id !in 1..65534 || List(4) { fields.int }.any { it != 0 }) return null
        val size = fields.uint32()
        if (size !in 44L..65536L || fields.u16() != 1) return null
        return id to size.toInt()
    }

    fun rangeStatus(size: Long?, offset: Long, requested: Int) = when {
        size == null -> 0x11
        offset >= size -> 4
        requested == 0 -> 5
        else -> 0
    }
}
