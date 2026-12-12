/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.app.Application
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class, shadows = [PosixAtomicFileShadow::class])
class NativeGameRestoreStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val record = NativeGameRestoreRecord("01234567-89ab-cdef-0123-456789abcdef", 12, 7,
        listOf(1, 2, 3, 4, 5, 6), 9, 20, 33, 75, 1_000_000L)

    @Test fun onlyTheSameRecordCanBeClearedAfterRecreatingTheStore() {
        val file = File(folder.root, "restore")
        val store = NativeGameRestoreStore(file)
        assertNull(store.load(record.peer))
        assertTrue(store.remember(record))
        val reopened = NativeGameRestoreStore(file)
        val other = record.copy(serial = 13)
        assertFalse(reopened.remember(other))
        reopened.forget(other)
        assertEquals(record, reopened.load(record.peer))
        reopened.forget(record)
        assertNull(NativeGameRestoreStore(file).load(record.peer))
    }

    @Test fun onlyTheExactPendingRestoreCanMoveToANewStart() {
        val file = File(folder.root, "restore")
        val store = NativeGameRestoreStore(file)
        val next = record.copy(serial = 13, encoder = 21, startedNs = 2_000_000L)
        assertFalse(store.remember(next, record))
        assertTrue(store.remember(record))
        assertFalse(store.remember(next.copy(peer = record.peer.reversed()), record))
        assertFalse(store.remember(next, record.copy(lease = 1)))
        assertTrue(store.remember(next, record))
        store.forget(record)
        assertEquals(next, NativeGameRestoreStore(file).load(record.peer))
    }

    @Test fun aLegacyRecordMigratesWithoutBlockingAnotherPair() {
        val file = File(folder.root, "restore")
        val scoped = File(folder.root, "restore-010203040506")
        val store = NativeGameRestoreStore(file)
        assertTrue(store.remember(record))
        assertTrue(scoped.renameTo(file))

        val other = record.copy(peer = record.peer.reversed())
        assertNull(store.load(other.peer))
        assertTrue(store.remember(other))
        assertTrue(file.exists())

        val reopened = NativeGameRestoreStore(file)
        assertEquals(record, reopened.load(record.peer))
        assertFalse(file.exists())
        assertTrue(scoped.exists())
        reopened.forget(other)
        assertNull(reopened.load(other.peer))
        assertEquals(record, reopened.load(record.peer))
    }

    @Test fun aCorruptRecordCannotBeReplacedWithAnUnrelatedWrite() {
        val file = File(folder.root, "restore").apply { writeBytes(byteArrayOf(0, 0, 0, 4)) }
        val store = NativeGameRestoreStore(file)
        assertThrows(IllegalArgumentException::class.java) { store.load(record.peer) }
        assertThrows(IllegalArgumentException::class.java) { store.remember(record) }
        assertArrayEquals(byteArrayOf(0, 0, 0, 4), file.readBytes())
    }
}
