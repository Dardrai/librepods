/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.core.bluetooth.att.types.parseSavedHearingDiagnostics
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant

class HearingDiagnosticStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = Instant.ofEpochSecond(1_800_000_100)
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private fun saved(stamp: Long) = parseSavedHearingDiagnostics(
        ByteBuffer.allocate(71).order(ByteOrder.LITTLE_ENDIAN).put(8).putLong(stamp).putLong(stamp)
            .putInt(1 shl 10).array(), 0x2027)!!

    @Test fun historyPersistsPerPairAndCannotOverwriteTheOriginal() {
        val original = folder.newFile("original.bin").apply { writeText("original") }
        val stamp = now.epochSecond - 5
        fun read(pair: String, delta: Int) = HearingDiagnosticStore(folder.root).observe(pair, saved(stamp + delta), now)
        assertEquals(1, read(a, 0)!!.updates)
        assertEquals(1, read(a, 0)!!.updates)
        assertEquals(2, read(a, 1)!!.left.rearVent)
        assertEquals(1, read(b, 1)!!.left.rearVent)
        assertNull(read(a, 0))
        assertEquals(2, read(a, 1)!!.updates)
        assertEquals(3, folder.root.listFiles()!!.size)
        assertEquals("original", original.readText())
        assertThrows(IllegalArgumentException::class.java) { read("../other", 0) }
    }

    @Test fun swappedCorruptOrPartialFileFailsClosedAndIsPreserved() {
        val store = HearingDiagnosticStore(folder.root)
        store.observe(a, saved(now.epochSecond - 1), now)
        val file = folder.root.listFiles()!!.single()
        val bytes = file.readBytes()
        assertEquals(38, bytes.size)
        val other = folder.root.resolve(file.name.replace(a, b))
        for (invalid in listOf(bytes, bytes.copyOf(20), bytes + 0.toByte())) {
            other.writeBytes(invalid)
            assertThrows(Exception::class.java) { store.observe(b, saved(now.epochSecond), now) }
            assertArrayEquals(invalid, other.readBytes())
        }
        val corrupt = bytes.clone().also { it[11] = (it[11].toInt() xor 1).toByte() }
        file.writeBytes(corrupt)
        assertThrows(IllegalStateException::class.java) { store.observe(a, saved(now.epochSecond), now) }
        assertArrayEquals(corrupt, file.readBytes())
    }
}
