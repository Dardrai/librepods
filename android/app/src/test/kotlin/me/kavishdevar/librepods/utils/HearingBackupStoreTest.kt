/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HearingBackupStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val first = "ab".repeat(32)
    private val second = "cd".repeat(32)
    private val sample = ByteArray(409) { it.toByte() }
    private fun store() = HearingBackupStore(folder.root)
    private fun files() = folder.root.listFiles()!!.filter { it.extension == "bin" }

    @Test fun onePlainFilePerPairCanBeReadAfterReopening() {
        assertNull(store().load(first))
        store().saveNew(first, sample)
        val file = folder.root.listFiles()!!.single()
        val bytes = file.readBytes()
        assertEquals(sample.size + 4, bytes.size)
        assertArrayEquals(sample, bytes.copyOf(sample.size))
        assertEquals(CRC32().apply { update(sample) }.value.toInt(),
            java.nio.ByteBuffer.wrap(bytes, sample.size, 4).int)
        assertArrayEquals(sample, store().load(first))
        assertThrows(IllegalStateException::class.java) { store().saveNew(first, byteArrayOf(0)) }
        assertArrayEquals(bytes, file.readBytes())
        assertNull(store().load(second))
        store().saveNew(second, sample.reversedArray())
        assertArrayEquals(sample.reversedArray(), store().load(second))
        assertArrayEquals(sample, store().load(first))
    }

    @Test fun damagedFilesAreNeitherAbsentNorReplaceable() {
        store().saveNew(first, sample)
        val original = files().single()
        val bytes = original.readBytes()
        for (invalid in listOf(
            byteArrayOf(), bytes.copyOf(2), bytes.copyOf(bytes.size - 1), bytes + 0.toByte(),
            bytes.copyOf().apply { this[0]++ }, bytes.copyOf().apply { this[lastIndex]++ },
        )) {
            original.writeBytes(invalid)
            assertThrows(Exception::class.java) { store().load(first) }
            assertThrows(IllegalStateException::class.java) { store().saveNew(first, sample) }
            assertArrayEquals(invalid, original.readBytes())
        }
    }

    @Test fun badPairOrInvalidSizeLeavesNoFile() {
        for (invalid in listOf("", "../bad", "ab".repeat(33), "g".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { store().load(invalid) }
            assertThrows(IllegalArgumentException::class.java) { store().saveNew(invalid, sample) }
        }
        for (size in listOf(0, 4097))
            assertThrows(IllegalArgumentException::class.java) { store().saveNew(first, ByteArray(size)) }
        assertTrue(files().isEmpty())
    }

    @Test fun twoWritersCannotPublishDifferentOriginals() {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val attempts = listOf(sample, sample.reversedArray()).map { candidate ->
                pool.submit<ByteArray?> {
                    start.await()
                    try {
                        store().saveNew(first, candidate)
                        candidate
                    } catch (_: IllegalStateException) { null }
                }
            }
            start.countDown()
            val winner = attempts.mapNotNull { it.get(10, TimeUnit.SECONDS) }.single()
            assertArrayEquals(winner, store().load(first))
            assertEquals(1, folder.root.listFiles()!!.size)
        } finally {
            pool.shutdownNow()
        }
    }
}
