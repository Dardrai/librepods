/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.zip.CRC32

/** A plain binary record plus a four-byte corruption check. Only the main app writes it. */
internal class HearingBackupStore(private val directory: File) {
    constructor(context: Context) : this(context.noBackupFilesDir)

    fun load(pair: String): ByteArray? {
        val target = fileFor(pair)
        val input = try {
            Files.newInputStream(target.toPath())
        } catch (_: NoSuchFileException) {
            return null
        }
        return DataInputStream(input).use {
            val size = target.length() - Int.SIZE_BYTES
            require(size in 1..4096L)
            val payload = ByteArray(size.toInt()).also(it::readFully)
            check(it.readInt() == checksum(payload) && it.read() == -1)
            payload
        }
    }

    fun saveNew(pair: String, payload: ByteArray) = synchronized(lock) {
        require(payload.size in 1..4096)
        val target = fileFor(pair)
        check(!target.exists())
        val temp = File.createTempFile("hearing-", ".pending", directory)
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(payload)
                DataOutputStream(stream).writeInt(checksum(payload))
                stream.fd.sync()
            }
            // Publish the complete file without replacing an earlier original.
            Files.move(temp.toPath(), target.toPath())
            check(payload.contentEquals(load(pair)))
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun fileFor(pair: String): File {
        require(pair.matches(Regex("[0-9a-f]{64}")))
        return File(directory, "hearing-original-$pair.bin")
    }

    private fun checksum(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()

    private companion object {
        val lock = Any()
    }
}
