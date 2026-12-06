/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer

/** Metadata for the offered portion of Apple's A3064 SuperBinary. The ZIP entry has a separate trailer. */
class FirmwareOffer private constructor(val version: List<Long>, val size: Long, val payloadCount: Int,
    private val images: List<Image>) {
    private data class Image(val tag: Int, val offset: Long, val end: Long)
    val hasCaseImages = images.map { it.tag }.containsAll(caseTags)

    internal fun containsImageBytes(model: String?, offset: Long, count: Int): Boolean = images.any {
        val target = if (model == "A3122") it.tag in caseTags else it.tag == FTAB
        target && offset < it.end && offset + count > it.offset
    }

    internal fun body(assetId: Int): ByteArray = ByteBuffer.allocate(30).apply {
        putInt(0)
        putShort(1)
        putShort(assetId.toShort())
        version.forEach { putInt(it.toInt()) }
        putInt(size.toInt())
        putShort(payloadCount.toShort())
    }.array()

    internal fun olderThan(other: List<Long>): Boolean =
        version.indices.firstOrNull { version[it] != other[it] }?.let { version[it] < other[it] } ?: false

    companion object {
        fun fromSuperBinary(headerAndRows: ByteArray): FirmwareOffer? {
            if (headerAndRows.size < 44) return null
            val data = ByteBuffer.wrap(headerAndRows)
            if (data.int != 3 || data.int != 44) return null
            val size = data.uint32()
            val version = List(4) { data.uint32() }
            if (!data.rangeWithin(size)) return null
            val table = data.uint32()
            val tableSize = data.uint32()
            if (table != 44L || tableSize !in 40L..(40L * 65535) || tableSize % 40L != 0L) return null
            if (table + tableSize > minOf(size, headerAndRows.size.toLong())) return null
            val count = (tableSize / 40).toInt()
            val images = data.images(count, size) ?: return null
            if (images.none { it.tag == FTAB }) return null
            return FirmwareOffer(version, size, count, images)
        }

        private val caseTags = setOf(0x42415050, 0x4e455246, 0x524f5345, 0x53544657) // BAPP, NERF, ROSE, STFW

        private const val FTAB = 0x46544142

        private fun ByteBuffer.images(count: Int, size: Long): List<Image>? {
            val images = mutableListOf<Image>()
            repeat(count) {
                if (int != 40) return null
                val tag = int
                position(position() + 16)
                if (!rangeWithin(size)) return null
                val offset = uint32()
                val length = uint32()
                if (offset + length > size) return null
                if (length > 0 && (tag == FTAB || tag in caseTags)) images += Image(tag, offset, offset + length)
            }
            return images
        }

        private fun ByteBuffer.rangeWithin(size: Long) = uint32() + uint32() <= size
    }
}

internal fun ByteBuffer.uint32() = int.toLong() and 0xffffffffL
