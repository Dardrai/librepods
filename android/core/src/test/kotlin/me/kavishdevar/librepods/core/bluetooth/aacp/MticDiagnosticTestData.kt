/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Synthetic layouts for boundary tests, not recordings from a device. */
internal object MticDiagnosticTestData {
    data class Row(val metadata: ByteArray, val payload: ByteArray, val tag: Int = CaseMtic.TAG)
    data class Asset(val offer: ByteArray, val bytes: ByteArray)

    fun metadata(event: Int = MticReportParser.AUDIO, model: String = "A3064"): ByteArray =
        ByteBuffer.allocate(25).putInt(0x20158200).putInt(5).put(model.toByteArray(Charsets.US_ASCII))
            .putInt(0x20158201).putInt(4).putInt(event).array()

    fun audio(): Row {
        val payload = ByteBuffer.allocate(451).order(ByteOrder.LITTLE_ENDIAN)
        payload.put(0x35, 1).put(0x50, 2).putInt(0x40, 0x9102f0).putInt(0x4c, MticReportParser.AUDIO)
            .put(0x51, 2).put(0x52, 3).putShort(0x53, 5)
        listOf(4, 4, 1, 0, 0).forEachIndexed { index, value -> payload.putShort(0x73 + index * 2, value.toShort()) }
        listOf(1, 257, 32768, 65535).forEachIndexed { index, value -> payload.putShort(0x55 + index * 2, value.toShort()) }
        listOf(2, 258, 32769, 65534).forEachIndexed { index, value -> payload.putShort(0x5f + index * 2, value.toShort()) }
        payload.putShort(0x5d, 1234) // Unassigned fifth slot must not be interpreted.
        payload.putShort(0x67, 5678)
        return Row(metadata(), payload.array())
    }

    fun asset(rows: List<Row>, globalMetadata: ByteArray = byteArrayOf(), id: Int = 1): Asset {
        val tableEnd = 44 + 40 * rows.size
        val size = tableEnd + globalMetadata.size + rows.sumOf { it.metadata.size + it.payload.size }
        val offer = ByteBuffer.allocate(30).putInt(CaseMtic.TAG).putShort(10).putShort(id.toShort())
            .putInt(9).putInt(1).putInt(47).putInt(0).putInt(size).putShort(rows.size.toShort()).array()
        val data = ByteBuffer.allocate(size).putInt(2).putInt(44).putInt(size)
            .putInt(9).putInt(1).putInt(47).putInt(0).putInt(tableEnd).putInt(globalMetadata.size)
            .putInt(44).putInt(40 * rows.size)
        data.position(tableEnd)
        data.put(globalMetadata)
        var offset = data.position()
        rows.forEachIndexed { index, row ->
            data.position(44 + index * 40)
            data.putInt(40).putInt(row.tag).putLong(0).putLong(0).putInt(offset).putInt(row.metadata.size)
                .putInt(offset + row.metadata.size).putInt(row.payload.size)
            data.position(offset)
            data.put(row.metadata).put(row.payload)
            offset = data.position()
        }
        return Asset(offer, data.array())
    }

    fun collect(asset: Asset, token: Long? = 1, sequence: Long = 1, chunk: Int = 7): CaseMtic {
        val context = token?.let { MticCaptureContext(it, "synthetic-session", sequence, 0, 1000) }
        val reader = requireNotNull(CaseMtic.from(asset.offer, readBatteryHealth = true, diagnosticContext = context))
        while (reader.result == 0) {
            val count = minOf(reader.requested, chunk)
            check(count > 0)
            reader.consume(ByteBuffer.wrap(asset.bytes, reader.offset, count))
        }
        return reader
    }

    fun complete(rows: List<Row> = listOf(audio()), token: Long = 1, sequence: Long = 1,
        peerModel: String = "A3064", firmware: String? = "9B47", globalMetadata: ByteArray = byteArrayOf()): MticDiagnosticAsset =
        requireNotNull(collect(asset(rows, globalMetadata), token, sequence).takeDiagnostics(0, peerModel, firmware, 6, 2000))
}
