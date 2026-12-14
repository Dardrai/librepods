/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import me.kavishdevar.librepods.core.devices.FirmwareFamily
import java.nio.ByteBuffer

/** The family comes from the verified Apple package. The SuperBinary header alone cannot identify it. */
class FirmwareOffer private constructor(
    val family: FirmwareFamily, val version: List<Long>, val size: Long, val payloadCount: Int,
    private val images: List<Image>,
) {
    private data class Image(val tag: Int, val offset: Long, val end: Long)
    private val caseTags = when (family) {
        FirmwareFamily.PRO_3 -> setOf(BAPP, NERF, ROSE, STFW)
        FirmwareFamily.PRO_2_LIGHTNING -> setOf(NERF, R1FW, STFW)
        FirmwareFamily.PRO_2_USBC -> setOf(NERF, R1FW, STFC)
        FirmwareFamily.AIRPODS_4, FirmwareFamily.AIRPODS_5 -> setOf(STFW)
        FirmwareFamily.AIRPODS_4_ANC, FirmwareFamily.AIRPODS_5_WCC -> setOf(NERF, STFW)
    }

    // The Pro 2 package can contain both STM images. Only the matching one counts
    // toward completeness or transfer progress on this case.
    val hasCaseImages = completeCaseLayout()

    private fun completeCaseLayout(): Boolean {
        val alternate = when (family) {
            FirmwareFamily.PRO_2_LIGHTNING -> STFC
            FirmwareFamily.PRO_2_USBC -> STFW
            else -> null
        }
        val found = images.map { it.tag }.filterNot { it == FTAB || it == alternate }
        return found.size == caseTags.size && found.containsAll(caseTags)
    }

    internal fun containsImageBytes(model: String?, offset: Long, count: Int): Boolean {
        if (model !in family.components) return false
        if (count <= 0 || offset !in 0L..(size - count)) return false
        val bud = model in family.budModels
        return images.any {
            val target = if (bud) it.tag == FTAB else it.tag in caseTags
            target && offset < it.end && offset + count > it.offset
        }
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
        fun fromSuperBinary(headerAndRows: ByteArray, family: FirmwareFamily = FirmwareFamily.PRO_3): FirmwareOffer? {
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
            return FirmwareOffer(family, version, size, count, images)
        }

        private const val FTAB = 0x46544142
        private const val BAPP = 0x42415050
        private const val NERF = 0x4e455246
        private const val R1FW = 0x52314657
        private const val ROSE = 0x524f5345
        private const val STFC = 0x53544643
        private const val STFW = 0x53544657
        private val imageTags = setOf(FTAB, BAPP, NERF, R1FW, ROSE, STFC, STFW)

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
                if (length > 0 && tag in imageTags) images += Image(tag, offset, offset + length)
            }
            return images
        }

        private fun ByteBuffer.rangeWithin(size: Long) = uint32() + uint32() <= size
    }
}

internal fun ByteBuffer.uint32() = int.toLong() and 0xffffffffL
