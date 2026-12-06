/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer

enum class FirmwareOfferOutcome { UNAVAILABLE, BUSY, INCOMPATIBLE, DOWNGRADE, TIMEOUT, ACKNOWLEDGED, DATA_REQUESTED, PROCESSED }

data class FirmwareOfferResult(
    val outcome: FirmwareOfferOutcome,
    val processingFlags: Int? = null,
    val requestedOffset: Long? = null,
    val requestedLength: Int? = null,
    val withdrawn: Boolean = false,
    val offerSent: Boolean = false,
)

/** One offer to the primary earbud. This probe cannot send firmware bytes or apply a staged asset. */
internal class FirmwareOfferProbe(
    private val assetId: Int,
    private val log: (String) -> Unit,
    private val write: (ByteArray) -> Boolean,
) {
    private val incoming = Channel<Pair<Int, ByteArray>>(16)
    private var sequence = 0
    private var offered = false
    private var acknowledged = false

    fun close() { incoming.close() }

    fun feed(packet: ByteArray) {
        if (packet.size !in 14..128 || !validAacpMessage(packet) || packet[4].toInt() != 0x4f) return
        val outerLength = (packet[6].toInt() and 255) or ((packet[7].toInt() and 255) shl 8)
        val data = ByteBuffer.wrap(packet).apply { position(8) }
        val type = data.u16()
        if (outerLength != packet.size - 8 || data.u16() != packet.size - 14) return
        if (type in receivedTypes) incoming.trySend(type to packet.copyOfRange(14, packet.size))
    }

    suspend fun run(asset: FirmwareOffer): FirmwareOfferResult {
        var withdrawn = false
        val result = try {
            withTimeoutOrNull(12_000) { compareAndOffer(asset) } ?: timeout()
        } catch (error: IOException) {
            log("unavailable: ${error.message}")
            FirmwareOfferResult(FirmwareOfferOutcome.UNAVAILABLE)
        } finally {
            if (offered) {
                withdrawn = withContext(NonCancellable) {
                    try {
                        log("withdraw offer")
                        send(0x0c, words(assetId))
                        withTimeoutOrNull(1500) { await(0x10) { it.contentEquals(words(assetId)) }; true } == true
                    } catch (error: IOException) {
                        log("withdraw unavailable: ${error.message}")
                        false
                    }
                }
            }
        }
        log("response=${result.outcome} offerSent=$offered withdrawn=$withdrawn" +
            " flags=${result.processingFlags} offset=${result.requestedOffset} length=${result.requestedLength}")
        return result.copy(withdrawn = withdrawn, offerSent = offered)
    }

    private suspend fun compareAndOffer(asset: FirmwareOffer): FirmwareOfferResult {
        log("sync")
        send(0)
        await(0) { it.isEmpty() }
        log("version negotiation")
        send(1, words(7))
        val version = await(2)
        if (FirmwareProtocolReply.parse(ByteBuffer.wrap(version))?.supportsUpdate != true) return incompatible()

        if (!matchesRootModel()) return incompatible()
        val active = readVersion(5) ?: return incompatible()
        if (asset.olderThan(active)) return FirmwareOfferResult(FirmwareOfferOutcome.DOWNGRADE)
        val staged = readVersion(6) ?: return incompatible()
        if (staged.any { it != 0L }) return FirmwareOfferResult(FirmwareOfferOutcome.BUSY)
        val offer = asset.body(assetId)
        log("asset offer")
        send(5, offer)
        offered = true
        val first = observe(asset, offer)
        if (first.outcome != FirmwareOfferOutcome.ACKNOWLEDGED) return first
        acknowledged = true
        return withTimeoutOrNull(2000) { observe(asset, offer) } ?: timeout()
    }

    private suspend fun matchesRootModel(): Boolean {
        log("root model")
        send(0xffff, modelRequest)
        val model = await(0xffff) { it.size >= 13 && it.copyOfRange(0, 5).contentEquals(modelResponse.copyOf(5)) }
        if (model.size != modelResponse.size + 5 || !model.copyOfRange(0, modelResponse.size).contentEquals(modelResponse)) return false
        val product = model.decodeToString(modelResponse.size)
        if (product.matches(Regex("A[0-9]{4}"))) log("root product=$product")
        // Tahoe offered the same A3064 catalog asset to both of these earbud endpoints.
        return product == "A3063" || product == "A3064"
    }

    private suspend fun readVersion(property: Int): List<Long>? {
        log(if (property == 5) "active firmware" else "staged firmware")
        send(3, ByteBuffer.allocate(4).putInt(property).array())
        val reply = await(4) { it.size >= 6 && ByteBuffer.wrap(it).getInt(2) == property }
        if (reply.size != 26) return null
        val fields = ByteBuffer.wrap(reply)
        if (fields.u16() != 0 || fields.int != property || fields.int != 16) return null
        return List(4) { fields.uint32() }.also { log("property=$property version=${it.joinToString(".")}") }
    }

    private suspend fun observe(asset: FirmwareOffer, offer: ByteArray): FirmwareOfferResult {
        while (true) {
            val (type, body) = receive()
            if (type == 0x0d && !acknowledged && body.contentEquals(offer))
                return FirmwareOfferResult(FirmwareOfferOutcome.ACKNOWLEDGED)
            if (body.size < 2 || ByteBuffer.wrap(body).u16() != assetId) continue
            val fields = ByteBuffer.wrap(body)
            fields.position(2)
            if (type == 6 && fields.remaining() == 6) {
                dataRequest(fields, asset)?.let { return it }
            }
            if (type == 9 && fields.remaining() == 2) {
                send(0x0f, body)
                return FirmwareOfferResult(FirmwareOfferOutcome.PROCESSED, processingFlags = fields.u16())
            }
        }
    }

    private fun dataRequest(fields: ByteBuffer, asset: FirmwareOffer): FirmwareOfferResult? {
        val offset = fields.uint32()
        val length = fields.u16()
        if (length == 0 || offset + length > asset.size) return null
        return FirmwareOfferResult(FirmwareOfferOutcome.DATA_REQUESTED, requestedOffset = offset, requestedLength = length)
    }

    private suspend fun await(type: Int, matches: (ByteArray) -> Boolean = { true }): ByteArray {
        while (true) {
            val (receivedType, body) = receive()
            if (receivedType == type && matches(body)) return body
        }
    }

    private suspend fun receive(): Pair<Int, ByteArray> {
        val message = incoming.receiveCatching().getOrNull() ?: throw IOException("Control connection closed")
        if (message.first == 0x17 && message.second.size == 2) send(0x18, words(0) + message.second)
        return message
    }

    private fun send(type: Int, body: ByteArray = byteArrayOf()) {
        val size = body.size + 6
        val packet = ByteBuffer.allocate(8 + size)
            .put(byteArrayOf(4, 0, 4, 0, 0x4f, 0, size.toByte(), (size shr 8).toByte()))
            .putShort(type.toShort()).putShort(body.size.toShort()).putShort((++sequence).toShort()).put(body).array()
        if (!write(packet)) throw IOException("Control write failed")
    }

    private fun timeout() = FirmwareOfferResult(if (acknowledged) FirmwareOfferOutcome.ACKNOWLEDGED else FirmwareOfferOutcome.TIMEOUT)
    private fun incompatible() = FirmwareOfferResult(FirmwareOfferOutcome.INCOMPATIBLE)

    companion object {
        private val receivedTypes = setOf(0, 2, 4, 0xffff, 0x0d, 6, 9, 0x10, 0x17)
        private val modelRequest = byteArrayOf(0xbc.toByte(), 9, 0x63, 0, 0x20, 0, 0, 0, 1)
        private val modelResponse = byteArrayOf(0xbc.toByte(), 9, 0x63, 0, 0x21, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 5)
        private fun ByteBuffer.u16() = short.toInt() and 0xffff
        private fun words(vararg values: Int): ByteArray = ByteBuffer.allocate(values.size * 2).apply {
            values.forEach { putShort(it.toShort()) }
        }.array()
    }
}
