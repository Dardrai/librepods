/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.core.bluetooth.att.types.EarFaultHistory
import me.kavishdevar.librepods.core.bluetooth.att.types.HearingDiagnosticHistory
import me.kavishdevar.librepods.core.bluetooth.att.types.SavedHearingDiagnostics
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.zip.CRC32

/** A separate 38-byte observation file in noBackupFilesDir. Never open the hearing original. */
internal class HearingDiagnosticStore(private val directory: File) {
    fun observe(pair: String, sample: SavedHearingDiagnostics, now: Instant): HearingDiagnosticHistory? =
        synchronized(lock) {
            require(pair.matches(Regex("[0-9a-f]{64}")))
            val file = File(directory, "vent-history-$pair.bin").toPath()
            val old = try {
                DataInputStream(Files.newInputStream(file)).use { input ->
                    val bytes = ByteArray(SIZE).also(input::readFully)
                    check(input.read() == -1)
                    val buf = ByteBuffer.wrap(bytes)
                    check(buf.get().toInt() == 1 && buf.getInt(SIZE - 4) == checksum(pair, bytes))
                    fun ear() = EarFaultHistory(buf.long, List(8) { buf.get().toInt() })
                    HearingDiagnosticHistory(buf.get().toInt(), ear(), ear())
                }
            } catch (_: NoSuchFileException) {
                null
            }
            val updated = HearingDiagnosticHistory.observe(old, sample, now) ?: return@synchronized null
            if (updated != old) {
                val b = ByteBuffer.allocate(SIZE).put(1).put(updated.updates.toByte())
                for (ear in listOf(updated.left, updated.right)) {
                    b.putLong(ear.timestamp)
                    ear.streaks.forEach { b.put(it.toByte()) }
                }
                b.putInt(checksum(pair, b.array()))
                val temp = Files.createTempFile(directory.toPath(), "vent-", ".pending")
                try {
                    Files.write(temp, b.array())
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
            updated
        }

    private fun checksum(pair: String, bytes: ByteArray) = CRC32().apply {
        update(pair.toByteArray())
        update(bytes, 0, SIZE - 4)
    }.value.toInt()

    private companion object {
        const val SIZE = 1 + 1 + 2 * (8 + 8) + 4
        val lock = Any()
    }
}
