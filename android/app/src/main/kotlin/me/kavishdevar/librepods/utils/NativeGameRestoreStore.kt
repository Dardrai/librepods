/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.content.Context
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException

/** One native playback lease can leave the receiver's buffer changed after this app exits. */
internal class NativeGameRestoreStore(private val legacyFile: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "game-receiver-restore"))

    fun load(peer: List<Int>): NativeGameRestoreRecord? = synchronized(lock) {
        val file = fileFor(peer)
        val current = read(file)
        require(current == null || current.peer == peer)
        val legacy = AtomicFile(legacyFile)
        val migrated = read(legacy)?.takeIf { it.peer == peer } ?: return@synchronized current
        // If migration was interrupted between the copy and delete, the two records must agree.
        require(current == null || current == migrated)
        if (current == null) check(write(file, migrated))
        legacy.delete()
        migrated
    }

    fun remember(record: NativeGameRestoreRecord, replacing: NativeGameRestoreRecord? = null): Boolean = synchronized(lock) {
        require(record.valid)
        val previous = load(record.peer)
        // A resumed stream may inherit the exact outstanding normal-buffer
        // obligation. Never delete the old record before its successor is durable.
        if (previous != replacing) return@synchronized replacing == null && previous == record
        write(fileFor(record.peer), record)
    }

    fun forget(record: NativeGameRestoreRecord) = synchronized(lock) {
        if (load(record.peer) == record) fileFor(record.peer).delete()
    }

    private fun fileFor(peer: List<Int>): AtomicFile {
        require(peer.size == 6 && peer.all { it in 0..255 })
        val suffix = peer.joinToString("") { it.toString(16).padStart(2, '0') }
        return AtomicFile(File(legacyFile.parentFile, "${legacyFile.name}-$suffix"))
    }

    private fun write(file: AtomicFile, record: NativeGameRestoreRecord): Boolean {
        val stream = file.startWrite()
        var finished = false
        try {
            DataOutputStream(stream).apply {
                writeInt(1)
                writeUTF(record.server)
                writeLong(record.serial)
                writeLong(record.lease)
                for (byte in record.peer) writeByte(byte)
                writeLong(record.media)
                writeLong(record.encoder)
                writeShort(record.acl)
                writeShort(record.cid)
                writeLong(record.startedNs)
            }
            file.finishWrite(stream)
            finished = true
        } finally {
            if (!finished) file.failWrite(stream)
        }
        return read(file) == record
    }

    private fun read(file: AtomicFile): NativeGameRestoreRecord? {
        val stream = try {
            file.openRead()
        } catch (error: FileNotFoundException) {
            if (file.baseFile.exists()) throw error
            return null
        }
        return DataInputStream(stream).use {
            require(it.readInt() == 1)
            NativeGameRestoreRecord(it.readUTF(), it.readLong(), it.readLong(),
                List(6) { _ -> it.readUnsignedByte() }, it.readLong(), it.readLong(),
                it.readUnsignedShort(), it.readUnsignedShort(), it.readLong()).also { record ->
                require(record.valid && it.read() == -1)
            }
        }
    }

    private companion object { val lock = Any() }
}
